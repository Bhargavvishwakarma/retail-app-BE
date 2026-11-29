package com.retail.service;

import com.retail.tenancy.*;
import com.retail.model.*;
import com.retail.repository.AppUserRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import java.net.InetSocketAddress;
import java.util.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class ChatTenantIsolationTest {
    @Test void historyRequestsUseDistinctServerDerivedOwnersAndPreserveLegacyFirstStoreHistory() throws Exception {
        var mapper=new ObjectMapper();var captured=new java.util.concurrent.CopyOnWriteArrayList<com.fasterxml.jackson.databind.JsonNode>();
        HttpServer server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/internal/v1/conversations/list",exchange->{
            captured.add(mapper.readTree(exchange.getRequestBody()));byte[] response="{\"content\":[],\"hasMore\":false}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);exchange.close();
        });
        server.start();
        try {
            UUID uid=UUID.randomUUID();AppUser user=new AppUser();user.setId(uid);user.setEmail("owner@test.com");user.setRole(UserRole.OWNER);user.setActive(true);
            var users=mock(AppUserRepository.class);when(users.findByEmailIgnoreCase(user.getEmail())).thenReturn(Optional.of(user));
            var actor=new ActorAssertionService(Base64.getEncoder().encodeToString(new byte[32]));
            var service=new ChatService(users,actor,new InternalRequestSigner("test-internal-secret"),mapper,"http://127.0.0.1:"+server.getAddress().getPort());
            SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(user.getEmail(),null,List.of()));
            TenantInfo a=new TenantInfo(UUID.randomUUID(),1625,"s1625",uid,"OWNER",0,0),b=new TenantInfo(UUID.randomUUID(),9703,"s9703",uid,"OWNER",0,0);
            TenantContext.set(a);service.conversations(0,10);TenantContext.set(b);service.conversations(0,10);
            assertEquals(uid.toString(),captured.get(0).get("userId").asText());assertNotEquals(captured.get(0).get("userId"),captured.get(1).get("userId"));
            assertEquals(a.tenantId(),actor.verify(captured.get(0).get("actorToken").asText()).tenantId());assertEquals(b.tenantId(),actor.verify(captured.get(1).get("actorToken").asText()).tenantId());
            assertEquals(uid,actor.verify(captured.get(1).get("actorToken").asText()).userId());
        } finally {server.stop(0);TenantContext.clear();SecurityContextHolder.clearContext();}
    }
}
