package com.retail.service;

import com.retail.config.CacheNames;
import com.retail.dto.SaleRequest;
import com.retail.dto.SaleSummaryResponse;
import com.retail.model.*;
import com.retail.repository.CustomerRepository;
import com.retail.repository.ProductRepository;
import com.retail.repository.SaleRepository;
import com.retail.notification.event.InventoryChangeSource;
import com.retail.notification.event.InventoryStockChangedEvent;
import com.retail.notification.event.NotificationBusinessEventPublisher;
import com.retail.notification.event.SaleCompletedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Caching;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.LocalDate;
import java.util.List;
import java.util.ArrayList;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class SaleService {

    private static final LocalDateTime MIN_SALE_DATE = LocalDateTime.of(1, 1, 1, 0, 0);
    private static final LocalDateTime MAX_SALE_DATE = LocalDateTime.of(9999, 12, 31, 23, 59, 59, 999_999_999);

    private final SaleRepository saleRepository;
    private final ProductRepository productRepository;
    private final CustomerRepository customerRepository;
    private final NotificationBusinessEventPublisher notificationEventPublisher;

    public List<Sale> findAll() {
        return saleRepository.findAll(Sort.by(Sort.Direction.DESC, "saleDate"));
    }

    public Page<SaleSummaryResponse> findPage(int page, int size) {
        return findPage(page, size, null, null, null);
    }

    public Page<SaleSummaryResponse> findPage(int page, int size, LocalDate from, LocalDate to, String search) {
        if ((from == null) != (to == null) || (from != null && to.isBefore(from))) {
            throw new IllegalArgumentException("A valid start and end date are required");
        }
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "saleDate"));
        String normalizedSearch = search == null || search.isBlank() ? "" : search.trim();
        LocalDateTime start = from == null ? MIN_SALE_DATE : from.atStartOfDay();
        LocalDateTime endExclusive = to == null ? MAX_SALE_DATE : to.plusDays(1).atStartOfDay();
        return saleRepository.findSummariesFiltered(start, endExclusive, normalizedSearch, pageable);
    }

    public Sale findById(UUID id) {
        return saleRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Sale not found"));
    }

    @Transactional
    @Caching(evict = {
            @CacheEvict(cacheNames = CacheNames.DASHBOARD_SUMMARY, key = "T(com.retail.tenancy.TenantCacheKeys).today()"),
            @CacheEvict(cacheNames = CacheNames.DASHBOARD_OPERATIONAL, key = "T(com.retail.tenancy.TenantCacheKeys).today()"),
            @CacheEvict(cacheNames = CacheNames.DASHBOARD_ANALYTICS, allEntries = true)
    })
    public Sale createSale(SaleRequest request) {
        Sale sale = new Sale();
        sale.setSaleNumber("S-" + System.currentTimeMillis() + "-" + (int) (Math.random() * 1000));
        sale.setPaymentMethod(request.getPaymentMethod());
        sale.setSaleDate(com.retail.util.StoreTime.now());

        if (request.getCustomerId() != null) {
            Customer customer = customerRepository.findById(request.getCustomerId())
                    .orElseThrow(() -> new IllegalArgumentException("Customer not found: " + request.getCustomerId()));
            sale.setCustomer(customer);
        }

        BigDecimal total = BigDecimal.ZERO;
        List<InventoryStockChangedEvent> inventoryEvents = new ArrayList<>();

        for (SaleRequest.Item itemRequest : request.getItems()) {
            Product product = productRepository.findById(itemRequest.getProductId())
                    .orElseThrow(() -> new IllegalArgumentException("Product not found: " + itemRequest.getProductId()));

            if (!Boolean.TRUE.equals(product.getActive())) {
                throw new IllegalArgumentException("Product is inactive: " + product.getName());
            }
            if (product.getStockQuantity() < itemRequest.getQuantity()) {
                throw new IllegalArgumentException("Insufficient stock for " + product.getName()
                        + " (available: " + product.getStockQuantity() + ")");
            }

            BigDecimal unitPrice = itemRequest.getUnitPrice() == null ? product.getPrice() : itemRequest.getUnitPrice();
            BigDecimal cost = product.getCost() == null ? BigDecimal.ZERO : product.getCost();
            BigDecimal minimumPrice = cost.multiply(new BigDecimal("1.15")).setScale(2, RoundingMode.CEILING);
            if (unitPrice == null || unitPrice.compareTo(minimumPrice) < 0) {
                throw new IllegalArgumentException("Price for " + product.getName() + " must be at least Rs. " + minimumPrice + " (cost plus 15% profit)");
            }

            int previousStockQuantity = product.getStockQuantity();
            int currentStockQuantity = previousStockQuantity - itemRequest.getQuantity();
            product.setStockQuantity(currentStockQuantity);
            productRepository.save(product);
            inventoryEvents.add(new InventoryStockChangedEvent(
                    UUID.randomUUID(), product.getId(), product.getName(), previousStockQuantity,
                    currentStockQuantity, InventoryChangeSource.SALE));

            SaleItem item = new SaleItem();
            item.setSale(sale);
            item.setProduct(product);
            item.setQuantity(itemRequest.getQuantity());
            item.setUnitPrice(unitPrice);
            item.setSubtotal(unitPrice.multiply(BigDecimal.valueOf(itemRequest.getQuantity())));
            sale.getItems().add(item);

            total = total.add(item.getSubtotal());
        }

        sale.setTotalAmount(total);
        Sale savedSale = saleRepository.save(sale);
        notificationEventPublisher.publish(new SaleCompletedEvent(
                UUID.randomUUID(), savedSale.getId(), savedSale.getSaleNumber(), savedSale.getTotalAmount()));
        inventoryEvents.forEach(notificationEventPublisher::publish);
        return savedSale;
    }
}
