package com.retail.tenancy;

import com.retail.dto.*;
import com.retail.platform.*;
import com.retail.service.*;
import com.retail.repository.*;
import com.retail.notification.realtime.NotificationStreamService;
import com.retail.notification.repository.NotificationOutboxRepository;
import com.retail.model.*;
import com.zaxxer.hikari.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.*;
import org.springframework.test.web.servlet.*;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.cache.CacheManager;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.*;
import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers(disabledWithoutDocker=true)
@SpringBootTest(properties={"app.bootstrap-owner.email=", "app.jwt.secret=dGVzdC1qd3Qtc2lnbmluZy1rZXktZm9yLWludGVncmF0aW9uLXRlc3RzLTAxMjM0NTY=", "app.notifications.outbox.poll-interval-ms=600000", "app.notifications.sse-heartbeat-ms=600000"})
@AutoConfigureMockMvc
class Release1ATenantIntegrationTest {
    private record ProductSnapshot(UUID id,String name,String sku,String description,String size,String color,
                                   java.math.BigDecimal price,java.math.BigDecimal cost,
                                   Integer stockQuantity,Boolean active) {}
    private record CustomerSnapshot(UUID id,String name,String phone,String email,String address) {}

    @Container static PostgreSQLContainer<?> postgres=new PostgreSQLContainer<>("postgres:16-alpine");
    @DynamicPropertySource static void database(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url",postgres::getJdbcUrl); r.add("spring.datasource.username",postgres::getUsername); r.add("spring.datasource.password",postgres::getPassword);
    }
    @Autowired @Qualifier("platformDataSource") DataSource platformSource;
    @Autowired @Qualifier("tenantDataSource") DataSource tenantSource;
    @Autowired TenantProvisioningService provisioning;
    @Autowired AuthService auth;
    @Autowired JwtService jwt;
    @Autowired PasswordEncoder passwords;
    @Autowired ProductRepository products;
    @Autowired SaleService saleService;
    @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
    @Autowired CustomerRepository customers;
    @Autowired SaleRepository sales;
    @Autowired AppUserRepository users;
    @Autowired NotificationOutboxRepository outbox;
    @Autowired NotificationStreamService streams;
    @Autowired DashboardService dashboard;
    @Autowired CacheManager caches;
    @Autowired ActorAssertionService assertions;
    @Autowired AiRetailDataService ai;
    @Autowired MockMvc mvc;
    @Autowired com.fasterxml.jackson.databind.ObjectMapper objectMapper;
    @org.springframework.boot.test.mock.mockito.MockBean GoogleIdentityVerifier google;
    @Autowired com.retail.notification.outbox.NotificationOutboxProcessor processor;
    JdbcTemplate platform, tenant;
    TenantInfo a,b;
    UUID uid;
    @BeforeEach void seed() {
        TenantContext.clear(); streams.closeStreams();
        caches.getCacheNames().forEach(n->caches.getCache(n).clear());
        platform=new JdbcTemplate(platformSource); tenant=new JdbcTemplate(tenantSource);
        platform.update("DELETE FROM platform.users");
        platform.update("UPDATE platform.tenants SET status='ACTIVE'");
        UUID aid=platform.queryForObject("SELECT id FROM platform.tenants WHERE store_id=1625",UUID.class);
        platform.update("INSERT INTO platform.tenants(id,store_id,store_name,schema_name) VALUES (?,9703,'B','s9703') ON CONFLICT (store_id) DO NOTHING",UUID.randomUUID());
        UUID bid=platform.queryForObject("SELECT id FROM platform.tenants WHERE store_id=9703",UUID.class);
        provisioning.migrate(bid);
        uid=UUID.randomUUID();
        platform.update("INSERT INTO platform.users(id,email,name,password_hash) VALUES (?,'owner@test.com','Owner',?)",uid,passwords.encode("test-password"));
        a=new TenantInfo(aid,1625,"s1625",uid,"OWNER",0,0); b=new TenantInfo(bid,9703,"s9703",uid,"OWNER",0,0);
        for(var info:List.of(a,b)) {
            platform.update("INSERT INTO platform.tenant_memberships(user_id,tenant_id,role) VALUES (?,?,'OWNER')",uid,info.tenantId());
            TenantContext.set(info);
            tenant.execute("TRUNCATE notifications,notification_preferences,notification_outbox,sale_items,sales,products,categories,customers,auth_refresh_tokens,app_users CASCADE");
            tenant.update("INSERT INTO app_users(id,email,name,role,created_at) VALUES (?,'owner@test.com','Owner','OWNER',CURRENT_TIMESTAMP)",uid);
            int pc=info==a?100:30, cc=info==a?20:10, sc=info==a?50:15;
            tenant.update("INSERT INTO products(name,sku,price,stock_quantity,active) SELECT 'Product '||n,?||n,10,7,true FROM generate_series(1,?) n",info.schemaName(),pc);
            tenant.update("INSERT INTO customers(name) SELECT 'Customer '||n FROM generate_series(1,?) n",cc);
            tenant.update("INSERT INTO sales(sale_number,total_amount,sale_date,payment_method) SELECT ?||n,10,CURRENT_TIMESTAMP,'CASH' FROM generate_series(1,?) n",info.schemaName(),sc);
        }
        platform.update("UPDATE platform.tenants SET provisioning_state='READY' WHERE store_id IN (1625,9703)");
        TenantContext.clear();
    }
    @AfterEach void cleanup(){streams.closeStreams();TenantContext.clear();}
    String token(TenantInfo t){return jwt.createTenantToken(uid,t);}
    ResultActions request(TenantInfo t,String path) throws Exception {
        return mvc.perform(get(path).header("Authorization","Bearer "+token(t)));
    }
    UUID createIndependentOwner(String email,String name,String password,TenantInfo store) {
        UUID userId=UUID.randomUUID();
        platform.update("INSERT INTO platform.users(id,email,name,password_hash) VALUES (?,?,?,?)",
                userId,email,name,passwords.encode(password));
        platform.update("INSERT INTO platform.tenant_memberships(user_id,tenant_id,role) VALUES (?,?,'OWNER')",
                userId,store.tenantId());
        TenantInfo identity=new TenantInfo(store.tenantId(),store.storeId(),store.schemaName(),userId,"OWNER",0,0);
        TenantContext.set(identity);
        try {
            tenant.update("INSERT INTO app_users(id,email,name,role,created_at) VALUES (?,?,?,'OWNER',CURRENT_TIMESTAMP)",
                    userId,email,name);
        } finally {
            TenantContext.clear();
        }
        return userId;
    }
    ResultActions request(String accessToken,String path) throws Exception {
        return mvc.perform(get(path).header("Authorization","Bearer "+accessToken));
    }
    void assertProductUnchanged(String accessToken,ProductSnapshot expected) throws Exception {
        var result=request(accessToken,"/api/products/"+expected.id()).andExpect(status().isOk()).andReturn();
        Product actual=objectMapper.readValue(result.getResponse().getContentAsByteArray(),Product.class);
        assertEquals(expected.id(),actual.getId());
        assertEquals(expected.name(),actual.getName());
        assertEquals(expected.sku(),actual.getSku());
        assertEquals(expected.description(),actual.getDescription());
        assertEquals(expected.size(),actual.getSize());
        assertEquals(expected.color(),actual.getColor());
        assertEquals(expected.price(),actual.getPrice());
        assertEquals(expected.cost(),actual.getCost());
        assertEquals(expected.stockQuantity(),actual.getStockQuantity());
        assertEquals(expected.active(),actual.getActive());
    }
    void assertCustomerUnchanged(String accessToken,CustomerSnapshot expected) throws Exception {
        var result=request(accessToken,"/api/customers/"+expected.id()).andExpect(status().isOk()).andReturn();
        Customer actual=objectMapper.readValue(result.getResponse().getContentAsByteArray(),Customer.class);
        assertEquals(expected.id(),actual.getId());
        assertEquals(expected.name(),actual.getName());
        assertEquals(expected.phone(),actual.getPhone());
        assertEquals(expected.email(),actual.getEmail());
        assertEquals(expected.address(),actual.getAddress());
    }
    void assertCrossTenantReadMatchesMissing(String accessToken,String resourcePath,UUID foreignId,
                                             int expectedStatus,String code,String detail) throws Exception {
        var foreign=request(accessToken,resourcePath+"/"+foreignId)
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value(detail)).andReturn();
        var missing=request(accessToken,resourcePath+"/"+UUID.randomUUID())
                .andExpect(status().is(expectedStatus))
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(jsonPath("$.detail").value(detail)).andReturn();
        assertEquals(foreign.getResponse().getStatus(),missing.getResponse().getStatus());
    }
    void assertCrossTenantMutationsPreserveOwnedData(String attackingToken,String owningToken,
                                                      ProductSnapshot product,CustomerSnapshot customer) throws Exception {
        assertProductUnchanged(owningToken,product);
        mvc.perform(put("/api/products/"+product.id()).header("Authorization","Bearer "+attackingToken)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"name\":\"Cross tenant\",\"sku\":\"cross-tenant\",\"price\":1,\"stockQuantity\":1,\"active\":true}"))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("Product not found"));
        assertProductUnchanged(owningToken,product);

        assertProductUnchanged(owningToken,product);
        mvc.perform(delete("/api/products/"+product.id()).header("Authorization","Bearer "+attackingToken))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("Product not found"));
        assertProductUnchanged(owningToken,product);

        assertCustomerUnchanged(owningToken,customer);
        mvc.perform(put("/api/customers/"+customer.id()).header("Authorization","Bearer "+attackingToken)
                .contentType(MediaType.APPLICATION_JSON).content("{\"name\":\"Cross tenant\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("INVALID_ARGUMENT"))
                .andExpect(jsonPath("$.detail").value("Customer not found"));
        assertCustomerUnchanged(owningToken,customer);

        assertCustomerUnchanged(owningToken,customer);
        mvc.perform(delete("/api/customers/"+customer.id()).header("Authorization","Bearer "+attackingToken))
                .andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("NOT_FOUND"))
                .andExpect(jsonPath("$.detail").value("Customer not found"));
        assertCustomerUnchanged(owningToken,customer);
    }
    void rejectedAfter(String sql,Object...args) throws Exception {
        String old=token(a); platform.update(sql,args);
        mvc.perform(get("/api/products").header("Authorization","Bearer "+old)).andExpect(status().isUnauthorized());
        assertNull(TenantContext.get());
    }
    @Test void googleMultipleStoreLoginAndSelection() {
        org.mockito.Mockito.when(google.verify("google-test")).thenReturn(new GoogleIdentityVerifier.VerifiedGoogleIdentity("google-sub","owner@test.com","Owner",true));
        var response=(MultipleStoreSelectionResponse)auth.googleLogin("google-test");
        var selected=auth.selectStore(new StoreSelectionRequest(null,null,b.tenantId(),response.selectionToken()));
        assertEquals(b.tenantId().toString(),jwt.parse(selected.token()).get("tenant_id"));
        assertEquals(1,jwt.parse(selected.token()).get("ver",Integer.class));
    }
    @Test void switchingStoresClosesOldStreams() throws Exception {
        request(a,"/api/notifications/stream").andExpect(status().isOk());
        auth.selectStore(new StoreSelectionRequest("owner@test.com","test-password",b.tenantId()));
        TenantContext.set(a);assertEquals(0,streams.activeConnectionCount(uid));
    }
    @Test void suspendedTenantReceivesNoMoreSseEvents() throws Exception {
        var connection=request(a,"/api/notifications/stream").andReturn();
        platform.update("UPDATE platform.tenants SET status='SUSPENDED' WHERE id=?",a.tenantId());
        streams.publish(a.tenantId(),uid,Map.of("secret","must-not-deliver"),"event-after-suspension");
        assertFalse(connection.getResponse().getContentAsString().contains("must-not-deliver"));
        TenantContext.set(a);assertEquals(0,streams.activeConnectionCount(uid));
    }
    @Test void tenantSwitchInsideTransactionIsRejected() {
        TenantContext.set(a);
        org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(true);
        try { assertThrows(IllegalStateException.class,()->TenantContext.set(b));assertEquals(a,TenantContext.require()); }
        finally { org.springframework.transaction.support.TransactionSynchronizationManager.setActualTransactionActive(false); }
    }
    @Test void cacheEvictionDoesNotEvictOtherTenant() {
        var cache=caches.getCache(com.retail.config.CacheNames.DASHBOARD_ANALYTICS);
        TenantContext.set(a);String ka=TenantCacheKeys.range(java.time.LocalDate.now(),java.time.LocalDate.now());cache.put(ka,100);
        TenantContext.set(b);String kb=TenantCacheKeys.range(java.time.LocalDate.now(),java.time.LocalDate.now());cache.put(kb,30);
        TenantContext.set(a);cache.clear();assertNull(cache.get(ka));assertEquals(30,cache.get(kb,Integer.class));
    }
    @Test void receptionistInvitationAndRevocationUpdateMasterMembership() {
        TenantContext.set(a);var invite=new CreateReceptionistRequest();invite.setName("Desk");invite.setEmail("desk@test.com");
        var created=auth.createReceptionist(invite);
        assertEquals("RECEPTIONIST",platform.queryForObject("SELECT role FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",String.class,created.id(),a.tenantId()));
        auth.updateUserStatus("owner@test.com",created.id(),false);
        assertEquals("REVOKED",platform.queryForObject("SELECT status FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",String.class,created.id(),a.tenantId()));
        TenantContext.set(b);assertTrue(users.findById(created.id()).isEmpty());
    }
    @Test void outboxConsumerProcessesEachSchemaAndClearsContext() throws Exception {
        UUID event=UUID.randomUUID();var mapper=new com.fasterxml.jackson.databind.ObjectMapper();
        for(var info:List.of(a,b)) {
            TenantContext.set(info);UUID saleId=sales.findAll().getFirst().getId();
            String payload=mapper.writeValueAsString(new com.retail.notification.event.SaleCompletedEvent(event,saleId,info.schemaName()+"-sale",java.math.BigDecimal.TEN));
            tenant.update("INSERT INTO notification_outbox(id,event_type,aggregate_type,aggregate_id,payload) VALUES (?,'SALE_COMPLETED','SALE',?,?::jsonb)",event,saleId,payload);
        }
        TenantContext.clear();processor.processPendingEvents();assertNull(TenantContext.get());
        for(var info:List.of(a,b)) {
            TenantContext.set(info);assertEquals("PROCESSED",tenant.queryForObject("SELECT status FROM notification_outbox WHERE id=?",String.class,event));
            assertEquals(info.schemaName()+"-sale",tenant.queryForObject("SELECT metadata->>'saleNumber' FROM notifications WHERE event_id=?",String.class,event));
        }
    }
    @Test void twoWayHttpIsolationAndExceptionCleanup() throws Exception {
        TenantContext.set(a);UUID aid=products.findAll().getFirst().getId();TenantContext.set(b);UUID bid=products.findAll().getFirst().getId();
        request(a,"/api/products").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(100));
        request(b,"/api/products").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(30));
        request(a,"/api/products/"+bid).andExpect(status().isNotFound());assertNull(TenantContext.get());
        request(b,"/api/products/"+aid).andExpect(status().isNotFound());assertNull(TenantContext.get());
    }
    @Test void concurrentSalesCannotLoseStockUpdates() throws Exception {
        TenantContext.set(a);UUID productId=products.findAll().getFirst().getId();TenantContext.clear();
        var barrier=new CyclicBarrier(2);var transaction=new org.springframework.transaction.support.TransactionTemplate(transactionManager);
        try(var executor=Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> attempts=new ArrayList<>();
            for(int i=0;i<2;i++) attempts.add(executor.submit(()->{
                TenantContext.set(a);
                try {
                    transaction.executeWithoutResult(status->{
                        products.findById(productId).orElseThrow();
                        try { barrier.await(10,TimeUnit.SECONDS); } catch(Exception e){throw new RuntimeException(e);}
                        var item=new SaleRequest.Item();item.setProductId(productId);item.setQuantity(5);
                        var sale=new SaleRequest();sale.setPaymentMethod(PaymentMethod.CASH);sale.setItems(List.of(item));saleService.createSale(sale);
                    });return true;
                } catch(org.springframework.dao.OptimisticLockingFailureException expected) {return false;}
                finally {TenantContext.clear();}
            }));
            int succeeded=0;for(var attempt:attempts)if(attempt.get(20,TimeUnit.SECONDS))succeeded++;
            assertEquals(1,succeeded);
        }
        TenantContext.set(a);assertEquals(2,products.findById(productId).orElseThrow().getStockQuantity());assertEquals(51,sales.count());
        TenantContext.set(b);assertEquals(15,sales.count());
    }
    @Test void masterAuthenticationAndPasswordVerification(){assertInstanceOf(MultipleStoreSelectionResponse.class,auth.login(" OWNER@test.com ","test-password"));assertThrows(AuthService.InvalidCredentialsException.class,()->auth.login("owner@test.com","wrong"));}
    @Test void singleStoreAutomaticSelection(){platform.update("DELETE FROM platform.tenant_memberships WHERE tenant_id=?",b.tenantId()); var response=(AuthResponse)auth.login("owner@test.com","test-password");assertEquals(a.tenantId().toString(),jwt.parse(response.token()).get("tenant_id"));}
    @Test void multipleStoreSelectionUsesRestrictedTicket(){var response=(MultipleStoreSelectionResponse)auth.login("owner@test.com","test-password");assertEquals(2,response.stores().size());assertThrows(RuntimeException.class,()->jwt.parse(response.selectionToken()));var selected=auth.selectStore(new StoreSelectionRequest(null,null,b.tenantId(),response.selectionToken()));assertEquals(b.tenantId().toString(),jwt.parse(selected.token()).get("tenant_id"));}
    @Test void invalidMembershipIsRejected(){platform.update("DELETE FROM platform.tenant_memberships WHERE tenant_id=?",b.tenantId());assertThrows(RuntimeException.class,()->auth.selectStore(new StoreSelectionRequest("owner@test.com","test-password",b.tenantId())));}
    @Test void independentOwnersAuthenticateAndRemainIsolatedAcrossStores() throws Exception {
        String passwordA="owner-a-password",passwordB="owner-b-password";
        UUID ownerA=createIndependentOwner("owner-a@test.com","Owner A",passwordA,a);
        UUID ownerB=createIndependentOwner("owner-b@test.com","Owner B",passwordB,b);
        assertNotEquals(ownerA,ownerB);

        assertEquals(1,platform.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=? AND role='OWNER' AND status='ACTIVE'",Integer.class,ownerA,a.tenantId()));
        assertEquals(0,platform.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",Integer.class,ownerA,b.tenantId()));
        assertEquals(1,platform.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=? AND role='OWNER' AND status='ACTIVE'",Integer.class,ownerB,b.tenantId()));
        assertEquals(0,platform.queryForObject("SELECT count(*) FROM platform.tenant_memberships WHERE user_id=? AND tenant_id=?",Integer.class,ownerB,a.tenantId()));
        TenantContext.set(a);
        assertEquals("owner-a@test.com",tenant.queryForObject("SELECT email FROM app_users WHERE id=?",String.class,ownerA));
        assertEquals(0,tenant.queryForObject("SELECT count(*) FROM app_users WHERE id=?",Integer.class,ownerB));
        TenantContext.set(b);
        assertEquals("owner-b@test.com",tenant.queryForObject("SELECT email FROM app_users WHERE id=?",String.class,ownerB));
        assertEquals(0,tenant.queryForObject("SELECT count(*) FROM app_users WHERE id=?",Integer.class,ownerA));
        TenantContext.clear();

        AuthResponse loginA=(AuthResponse)auth.login("owner-a@test.com",passwordA);
        AuthResponse loginB=(AuthResponse)auth.login("owner-b@test.com",passwordB);
        var claimsA=jwt.parse(loginA.token());
        var claimsB=jwt.parse(loginB.token());
        assertEquals(ownerA.toString(),claimsA.getSubject());
        assertEquals(a.tenantId().toString(),claimsA.get("tenant_id",String.class));
        assertEquals(1625L,claimsA.get("store_id",Number.class).longValue());
        assertEquals("OWNER",claimsA.get("role",String.class));
        assertEquals(ownerB.toString(),claimsB.getSubject());
        assertEquals(b.tenantId().toString(),claimsB.get("tenant_id",String.class));
        assertEquals(9703L,claimsB.get("store_id",Number.class).longValue());
        assertEquals("OWNER",claimsB.get("role",String.class));
        assertNotNull(loginA.refreshToken());
        assertNotNull(loginB.refreshToken());
        int ownerARefreshSessions=platform.queryForObject("SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",
                Integer.class,ownerA);
        int ownerBRefreshSessions=platform.queryForObject("SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",
                Integer.class,ownerB);
        var ownerASelectionFailure=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->auth.selectStore(new StoreSelectionRequest("owner-a@test.com",passwordA,b.tenantId())));
        assertEquals(403,ownerASelectionFailure.getStatusCode().value());
        assertEquals(ownerARefreshSessions,platform.queryForObject(
                "SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",Integer.class,ownerA));
        assertEquals(ownerBRefreshSessions,platform.queryForObject(
                "SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",Integer.class,ownerB));
        var ownerBSelectionFailure=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->auth.selectStore(new StoreSelectionRequest("owner-b@test.com",passwordB,a.tenantId())));
        assertEquals(403,ownerBSelectionFailure.getStatusCode().value());
        assertEquals(ownerARefreshSessions,platform.queryForObject(
                "SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",Integer.class,ownerA));
        assertEquals(ownerBRefreshSessions,platform.queryForObject(
                "SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",Integer.class,ownerB));
        UUID noMembership=UUID.randomUUID();
        platform.update("INSERT INTO platform.users(id,email,name,password_hash) VALUES (?,'no-store@test.com','No Store',?)",
                noMembership,passwords.encode("no-store-password"));
        var noMembershipFailure=assertThrows(org.springframework.web.server.ResponseStatusException.class,
                ()->auth.login("no-store@test.com","no-store-password"));
        assertEquals(403,noMembershipFailure.getStatusCode().value());
        assertEquals(0,platform.queryForObject(
                "SELECT count(*) FROM platform.refresh_tokens WHERE user_id=?",Integer.class,noMembership));
        assertThrows(AuthService.InvalidCredentialsException.class,()->auth.login("owner-a@test.com","wrong-password"));
        assertThrows(AuthService.InvalidCredentialsException.class,()->auth.login("owner-a@test.com",passwordB));
        assertThrows(AuthService.InvalidCredentialsException.class,()->auth.login("owner-b@test.com",passwordA));

        TenantContext.set(a);
        Product productEntityA=products.findAll().getFirst();
        Customer customerEntityA=customers.findAll().getFirst();
        ProductSnapshot productA=new ProductSnapshot(productEntityA.getId(),productEntityA.getName(),
                productEntityA.getSku(),productEntityA.getDescription(),productEntityA.getSize(),
                productEntityA.getColor(),productEntityA.getPrice(),productEntityA.getCost(),
                productEntityA.getStockQuantity(),productEntityA.getActive());
        CustomerSnapshot customerA=new CustomerSnapshot(customerEntityA.getId(),customerEntityA.getName(),
                customerEntityA.getPhone(),customerEntityA.getEmail(),customerEntityA.getAddress());
        UUID saleA=sales.findAll().getFirst().getId();
        TenantContext.set(b);
        Product productEntityB=products.findAll().getFirst();
        Customer customerEntityB=customers.findAll().getFirst();
        ProductSnapshot productB=new ProductSnapshot(productEntityB.getId(),productEntityB.getName(),
                productEntityB.getSku(),productEntityB.getDescription(),productEntityB.getSize(),
                productEntityB.getColor(),productEntityB.getPrice(),productEntityB.getCost(),
                productEntityB.getStockQuantity(),productEntityB.getActive());
        CustomerSnapshot customerB=new CustomerSnapshot(customerEntityB.getId(),customerEntityB.getName(),
                customerEntityB.getPhone(),customerEntityB.getEmail(),customerEntityB.getAddress());
        UUID saleB=sales.findAll().getFirst().getId();
        TenantContext.clear();

        request(loginA.token(),"/api/products?tenant_id="+b.tenantId()+"&store_id=9703&schema=s9703")
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(100));
        request(loginB.token(),"/api/products?tenant_id="+a.tenantId()+"&store_id=1625&schema=s1625")
                .andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(30));
        request(loginA.token(),"/api/customers").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(20));
        request(loginB.token(),"/api/customers").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(10));
        request(loginA.token(),"/api/sales").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(50));
        request(loginB.token(),"/api/sales").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(15));
        assertCrossTenantReadMatchesMissing(loginA.token(),"/api/products",productB.id(),404,
                "NOT_FOUND","Product not found");
        assertCrossTenantReadMatchesMissing(loginB.token(),"/api/products",productA.id(),404,
                "NOT_FOUND","Product not found");
        assertCrossTenantReadMatchesMissing(loginA.token(),"/api/customers",customerB.id(),400,
                "INVALID_ARGUMENT","Customer not found");
        assertCrossTenantReadMatchesMissing(loginB.token(),"/api/customers",customerA.id(),400,
                "INVALID_ARGUMENT","Customer not found");
        assertCrossTenantReadMatchesMissing(loginA.token(),"/api/sales",saleB,400,
                "INVALID_ARGUMENT","Sale not found");
        assertCrossTenantReadMatchesMissing(loginB.token(),"/api/sales",saleA,400,
                "INVALID_ARGUMENT","Sale not found");
        assertCrossTenantMutationsPreserveOwnedData(loginA.token(),loginB.token(),productB,customerB);
        assertCrossTenantMutationsPreserveOwnedData(loginB.token(),loginA.token(),productA,customerA);

        String wrongMembershipToken=jwt.createTenantToken(ownerA,new TenantInfo(b.tenantId(),b.storeId(),b.schemaName(),ownerA,"OWNER",0,0));
        request(wrongMembershipToken,"/api/products").andExpect(status().isUnauthorized());
        assertNull(TenantContext.get());
        String wrongStoreClaim=jwt.createTenantToken(ownerA,new TenantInfo(a.tenantId(),b.storeId(),b.schemaName(),ownerA,"OWNER",0,0));
        request(wrongStoreClaim,"/api/products").andExpect(status().isUnauthorized());
        assertNull(TenantContext.get());
    }
    @Test void suspendedTenantRejectsOldToken() throws Exception{rejectedAfter("UPDATE platform.tenants SET status='SUSPENDED' WHERE id=?",a.tenantId());}
    @Test void revokedMembershipRejectsOldToken() throws Exception{rejectedAfter("UPDATE platform.tenant_memberships SET status='REVOKED' WHERE tenant_id=?",a.tenantId());}
    @Test void globalVersionInvalidatesOldToken() throws Exception{rejectedAfter("UPDATE platform.users SET token_version=1 WHERE id=?",uid);}
    @Test void membershipVersionInvalidatesOldToken() throws Exception{rejectedAfter("UPDATE platform.tenant_memberships SET membership_version=1 WHERE tenant_id=?",a.tenantId());}
    @Test void invalidTenantClaimsAreRejected() throws Exception{request(new TenantInfo(a.tenantId(),9703,"s9703",uid,"OWNER",0,0),"/api/products").andExpect(status().isUnauthorized());}
    @Test void schemaResolutionIgnoresRequestParameters() throws Exception{request(a,"/api/products?tenant_id="+b.tenantId()+"&schema=s9703&store_id=9703").andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(100));}
    @Test void missingContextNeverFallsBackToPublic(){assertThrows(org.springframework.jdbc.CannotGetJdbcConnectionException.class,()->tenant.queryForObject("SELECT count(*) FROM products",Long.class));assertThrows(IllegalArgumentException.class,()->new TenantInfo(a.tenantId(),1625,"public",uid,"OWNER",0,0));}
    @Test void platformDatasourceDoesNotFollowTenant(){TenantContext.set(a);assertEquals("platform",platform.queryForObject("SELECT current_schema()",String.class));assertThrows(RuntimeException.class,()->platform.queryForObject("SELECT count(*) FROM products",Long.class));}
    @Test void hikariReuseResetsSchemaEvenAfterAbortedTransaction() throws Exception {
        HikariConfig config=new HikariConfig();config.setJdbcUrl(postgres.getJdbcUrl());config.setUsername(postgres.getUsername());config.setPassword(postgres.getPassword());config.setMaximumPoolSize(1);config.setSchema("pg_catalog");
        try(HikariDataSource pool=new HikariDataSource(config)){
            DataSource routed=new com.retail.config.DataSourceConfiguration.TenantSchemaDataSource(pool);
            TenantContext.set(a);int pid;
            try(var c=routed.getConnection()){try(var r=c.createStatement().executeQuery("SELECT pg_backend_pid()")){r.next();pid=r.getInt(1);} c.setAutoCommit(false);assertThrows(java.sql.SQLException.class,()->c.createStatement().execute("SELECT 1/0"));}
            TenantContext.set(b);
            try(var c=routed.getConnection();var r=c.createStatement().executeQuery("SELECT pg_backend_pid(),current_schema(),(SELECT count(*) FROM products)")){assertTrue(r.next());assertEquals(pid,r.getInt(1));assertEquals("s9703",r.getString(2));assertEquals(30,r.getInt(3));}
            try(var c=pool.getConnection()){assertEquals("pg_catalog",c.getSchema());}
        }
    }
    @Test void concurrentRequestsNeverCrossSchemas() throws Exception {
        try(var executor=Executors.newFixedThreadPool(8)){
            List<Future<?>> jobs=new ArrayList<>();
            for(int i=0;i<80;i++){var info=i%2==0?a:b;jobs.add(executor.submit(()->{try{TenantContext.set(info);assertEquals(info.schemaName(),tenant.queryForObject("SELECT current_schema()",String.class));assertEquals(info==a?100L:30L,products.count());}finally{TenantContext.clear();}}));}
            for(var job:jobs)job.get(30,TimeUnit.SECONDS);
        }
    }
    @Test void productsAreIsolated(){TenantContext.set(a);assertEquals(100,products.count());UUID id=products.findAll().getFirst().getId();TenantContext.set(b);assertEquals(30,products.count());assertTrue(products.findById(id).isEmpty());}
    @Test void inventoryIsIsolated(){TenantContext.set(a);assertEquals(700,tenant.queryForObject("SELECT sum(stock_quantity) FROM products",Integer.class));TenantContext.set(b);assertEquals(210,tenant.queryForObject("SELECT sum(stock_quantity) FROM products",Integer.class));}
    @Test void salesAreIsolated(){TenantContext.set(a);assertEquals(50,sales.count());UUID id=sales.findAll().getFirst().getId();TenantContext.set(b);assertEquals(15,sales.count());assertTrue(sales.findById(id).isEmpty());}
    @Test void customersAreIsolated(){TenantContext.set(a);assertEquals(20,customers.count());UUID id=customers.findAll().getFirst().getId();TenantContext.set(b);assertEquals(10,customers.count());assertTrue(customers.findById(id).isEmpty());}
    @Test void dashboardSummariesAreActuallyCachedPerTenant(){TenantContext.set(a);assertEquals(100L,((Number)dashboard.getSummary().get("totalProducts")).longValue());TenantContext.set(b);assertEquals(30L,((Number)dashboard.getSummary().get("totalProducts")).longValue());TenantContext.set(a);assertEquals(100L,((Number)dashboard.getSummary().get("totalProducts")).longValue());}
    @Test void dashboardCacheKeysAreIndependent(){TenantContext.set(a);String ka=TenantCacheKeys.today();TenantContext.set(b);assertNotEquals(ka,TenantCacheKeys.today());var cache=caches.getCache(com.retail.config.CacheNames.DASHBOARD_SUMMARY);cache.put(ka,100);cache.put(TenantCacheKeys.today(),30);assertEquals(100,cache.get(ka,Integer.class));assertEquals(30,cache.get(TenantCacheKeys.today(),Integer.class));}
    @Test void notificationTablesAreIsolated(){TenantContext.set(a);assertEquals(0,tenant.queryForObject("SELECT count(*) FROM notifications",Integer.class));TenantContext.set(b);assertEquals("s9703",tenant.queryForObject("SELECT table_schema FROM information_schema.tables WHERE table_name='notifications' AND table_schema=current_schema()",String.class));}
    @Test void sseStreamsStayBoundToTenant() throws Exception {
        var sa=request(a,"/api/notifications/stream").andExpect(status().isOk()).andReturn();
        var sb=request(b,"/api/notifications/stream").andExpect(status().isOk()).andReturn();
        streams.publish(a.tenantId(),uid,Map.of("marker","A-only"),"event-a");
        assertTrue(sa.getResponse().getContentAsString().contains("A-only"));assertFalse(sb.getResponse().getContentAsString().contains("A-only"));
        streams.disconnectUser(uid);TenantContext.set(a);assertEquals(0,streams.activeConnectionCount(uid));TenantContext.set(b);assertEquals(0,streams.activeConnectionCount(uid));
    }
    @Test void outboxRetainsTenantAndRejectsSpoofedOwner(){TenantContext.set(a);UUID id=UUID.randomUUID();tenant.update("INSERT INTO notification_outbox(id,event_type,aggregate_type,aggregate_id,payload) VALUES (?,'TEST','PRODUCT',?,'{}')",id,id);assertEquals(a.tenantId(),outbox.findById(id).orElseThrow().getTenantId());assertThrows(RuntimeException.class,()->tenant.update("UPDATE notification_outbox SET tenant_id=? WHERE id=?",b.tenantId(),id));TenantContext.set(b);assertTrue(outbox.findById(id).isEmpty());}
    @Test void aiQueriesRouteToAuthenticatedTenantAndRejectRevocation(){
        TenantContext.set(a);String aa=assertions.mint(users.findById(uid).orElseThrow(),a);
        TenantContext.set(b);String ab=assertions.mint(users.findById(uid).orElseThrow(),b);
        TenantContext.clear();var query=new AiDataQueryRequest(AiDataQueryRequest.Operation.INVENTORY_SUMMARY,null,null,null,null,null,null);
        assertEquals(100L,((Number)ai.query(query,aa).getFirst().get("activeproducts")).longValue());assertNull(TenantContext.get());
        assertEquals(30L,((Number)ai.query(query,ab).getFirst().get("activeproducts")).longValue());assertNull(TenantContext.get());
        platform.update("UPDATE platform.users SET token_version=token_version+1 WHERE id=?",uid);
        assertThrows(org.springframework.web.server.ResponseStatusException.class,()->ai.query(query,aa));assertNull(TenantContext.get());
    }
    @Test void notificationsCannotBeReadAcrossTenants() throws Exception {
        TenantContext.set(a);UUID id=UUID.randomUUID();tenant.update("INSERT INTO notifications(id,event_id,recipient_user_id,type,category,title,message,severity) VALUES (?, ?,?,'LOW_STOCK','INVENTORY','A only','message','WARNING')",id,UUID.randomUUID(),uid);
        request(a,"/api/notifications/unread-count").andExpect(status().isOk()).andExpect(jsonPath("$.count").value(1));
        request(b,"/api/notifications/unread-count").andExpect(status().isOk()).andExpect(jsonPath("$.count").value(0));
        mvc.perform(patch("/api/notifications/"+id+"/read").header("Authorization","Bearer "+token(b))).andExpect(status().isNotFound());
    }
    @Test void actorAssertionsCarryAndValidateTenant(){TenantContext.set(a);var user=users.findById(uid).orElseThrow();String actor=assertions.mint(user,a);assertEquals(a.tenantId(),assertions.verify(actor).tenantId());assertThrows(IllegalArgumentException.class,()->assertions.mint(user,null));}
    @Test void flywayHistoriesAreSeparateAndProvisioningIsRepeatable(){provisioning.migrate(a.tenantId());provisioning.migrate(b.tenantId());assertEquals(9,platform.queryForObject("SELECT count(*) FROM platform.flyway_platform_history WHERE version IS NOT NULL",Integer.class));for(var t:List.of(a,b)){TenantContext.set(t);assertEquals(10,tenant.queryForObject("SELECT count(*) FROM flyway_tenant_history WHERE version IS NOT NULL",Integer.class));assertEquals(t==a?100:30,products.count());}}
    @Test void refreshRotationAndLogoutRevokeSessions(){var response=auth.selectStore(new StoreSelectionRequest("owner@test.com","test-password",a.tenantId()));var next=auth.refreshSession(new RefreshRequest(response.refreshToken(),a.tenantId()));assertThrows(RuntimeException.class,()->auth.refreshSession(new RefreshRequest(response.refreshToken(),a.tenantId())));TenantContext.set(a);auth.logout("owner@test.com");assertThrows(RuntimeException.class,()->auth.refreshSession(new RefreshRequest(next.refreshToken(),a.tenantId())));}
}




