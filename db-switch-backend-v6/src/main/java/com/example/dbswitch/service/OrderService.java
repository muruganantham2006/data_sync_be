package com.example.dbswitch.service;

import com.example.dbswitch.config.DatabaseRouter;
import com.example.dbswitch.model.Entities;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.Errors;
import com.example.dbswitch.store.DataStore;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Places a full order in the live database: checks the customer and coupon, reduces stock, then writes
 * orders, order_items, payments and inventory_movements together.
 */
@Service
public class OrderService {

    private final DatabaseRouter router;
    private final WriteGate gate;

    public OrderService(DatabaseRouter router, WriteGate gate) {
        this.router = router;
        this.gate = gate;
    }

    public Map<String, Object> place(Map<String, Object> body) {
        Long customerId = asLong(body.get("customer_id"), "customer_id");
        Object couponRaw = body.get("coupon_code");
        String couponCode = couponRaw == null ? "" : couponRaw.toString().trim();
        Object methodRaw = body.get("payment_method");
        String method = methodRaw == null || methodRaw.toString().isBlank() ? "CARD" : methodRaw.toString().trim();

        if (!(body.get("items") instanceof List<?> rawItems) || rawItems.isEmpty()) {
            throw new IllegalArgumentException("Add at least one item");
        }
        List<long[]> items = new ArrayList<>();
        for (Object raw : rawItems) {
            if (!(raw instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException("Each item needs product_id and quantity");
            }
            long productId = asLong(m.get("product_id"), "product_id");
            long quantity = asLong(m.get("quantity"), "quantity");
            if (quantity <= 0) {
                throw new IllegalArgumentException("quantity must be at least 1");
            }
            items.add(new long[]{productId, quantity});
        }
        return gate.write(() -> {
            DataStore store = router.activeStore();
            return store.inTransaction(() -> doPlace(store, customerId, couponCode, method, items));
        });
    }

    private Map<String, Object> doPlace(DataStore store, long customerId, String couponCode, String method,
                                        List<long[]> items) {
        EntityDef customers = Entities.get("customers");
        EntityDef products = Entities.get("products");
        EntityDef coupons = Entities.get("coupons");
        EntityDef orders = Entities.get("orders");
        EntityDef orderItems = Entities.get("order_items");
        EntityDef payments = Entities.get("payments");
        EntityDef movements = Entities.get("inventory_movements");
        LocalDateTime now = LocalDateTime.now().withNano(0);

        store.findById(customers, customerId)
                .orElseThrow(() -> new Errors.NotFound("Customer " + customerId + " not found"));

        Long couponId = null;
        int discount = 0;
        if (!couponCode.isEmpty()) {
            List<Map<String, Object>> found = store.findWhere(coupons, "code", couponCode);
            if (found.isEmpty()) {
                throw new IllegalArgumentException("Coupon '" + couponCode + "' not found");
            }
            Map<String, Object> coupon = found.get(0);
            LocalDateTime until = (LocalDateTime) coupon.get("valid_until");
            if (!Boolean.TRUE.equals(coupon.get("active")) || (until != null && until.isBefore(now))) {
                throw new IllegalArgumentException("Coupon '" + couponCode + "' is not valid");
            }
            couponId = (Long) coupon.get("id");
            discount = (Integer) coupon.get("discount_percent");
        }

        // reduce stock and price every line
        List<Map<String, Object>> lines = new ArrayList<>();
        List<String> orderProductNames = new ArrayList<>();
        BigDecimal subtotal = BigDecimal.ZERO;
        for (long[] item : items) {
            Map<String, Object> product = store.findById(products, item[0])
                    .orElseThrow(() -> new Errors.NotFound("Product " + item[0] + " not found"));
            if (!Boolean.TRUE.equals(product.get("active"))) {
                throw new Errors.Conflict(product.get("name") + " is not available");
            }
            if (!store.adjustStock(item[0], -(int) item[1], now)) {
                throw new Errors.Conflict("Only " + product.get("stock") + " units of "
                        + product.get("name") + " in stock");
            }
            if (product.get("name") != null) {
                orderProductNames.add(product.get("name").toString());
            }
            BigDecimal unit = (BigDecimal) product.get("price");
            BigDecimal lineTotal = unit.multiply(BigDecimal.valueOf(item[1])).setScale(2, RoundingMode.HALF_UP);
            subtotal = subtotal.add(lineTotal);
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("product_id", item[0]);
            line.put("quantity", (int) item[1]);
            line.put("unit_price", unit);
            line.put("line_total", lineTotal);
            lines.add(line);
        }
        BigDecimal total = subtotal.multiply(BigDecimal.valueOf(100 - discount))
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);

        Map<String, Object> order = new LinkedHashMap<>();
        order.put("customer_id", customerId);
        order.put("coupon_id", couponId);
        order.put("product_name", orderProductNames.isEmpty() ? null : String.join(", ", orderProductNames));
        order.put("status", "PLACED");
        order.put("total_amount", total);
        order.put("created_at", now);
        long orderId = store.insert(orders, order);

        for (Map<String, Object> line : lines) {
            line.put("order_id", orderId);
            store.insert(orderItems, line);

            Map<String, Object> movement = new LinkedHashMap<>();
            movement.put("product_id", line.get("product_id"));
            movement.put("change_qty", -(Integer) line.get("quantity"));
            movement.put("reason", "ORDER #" + orderId);
            movement.put("created_at", now);
            store.insert(movements, movement);
        }

        Map<String, Object> payment = new LinkedHashMap<>();
        payment.put("order_id", orderId);
        payment.put("method", method);
        payment.put("amount", total);
        payment.put("status", "PENDING");
        payment.put("paid_at", null);
        store.insert(payments, payment);

        Map<String, Object> result = new LinkedHashMap<>(store.findById(orders, orderId).orElseThrow());
        Map<String, Object> customer = store.findById(customers, customerId).orElse(null);
        if (customer != null) {
            result.put("customerName", customer.get("name"));
            result.put("email", customer.get("email"));
            if (customer.get("phone") != null) {
                result.put("phone", customer.get("phone"));
            }
            if (customer.get("city") != null) {
                result.put("city", customer.get("city"));
            }
        }
        if (!couponCode.isEmpty()) {
            result.put("couponCode", couponCode);
        }
        EntityDef categories = Entities.get("categories");
        EntityDef brands = Entities.get("brands");
        EntityDef suppliers = Entities.get("suppliers");
        List<Map<String, Object>> enrichedItems = new ArrayList<>();
        List<String> productNames = new ArrayList<>();
        for (Map<String, Object> item : store.findWhere(orderItems, "order_id", orderId)) {
            long prodId = ((Number) item.get("product_id")).longValue();
            Map<String, Object> product = store.findById(products, prodId).orElse(null);
            Map<String, Object> cleanItem = new LinkedHashMap<>();
            if (product != null) {
                putIfNotNull(cleanItem, "sku", product.get("sku"));
                putIfNotNull(cleanItem, "productName", product.get("name"));
                if (product.get("name") != null) {
                    productNames.add(product.get("name").toString());
                }
                putIfNotNull(cleanItem, "image_url", product.get("image_url"));
                putIfNotNull(cleanItem, "description", product.get("description"));
                putIfNotNull(cleanItem, "stock", product.get("stock"));
                putIfNotNull(cleanItem, "active", product.get("active"));
                putIfNotNull(cleanItem, "updated_at", product.get("updated_at"));
                putIfNotNull(cleanItem, "categoryName", refName(store, categories, product.get("category_id")));
                putIfNotNull(cleanItem, "brandName", refName(store, brands, product.get("brand_id")));
                putIfNotNull(cleanItem, "supplierName", refName(store, suppliers, product.get("supplier_id")));
            }
            cleanItem.put("quantity", item.get("quantity"));
            cleanItem.put("price", item.get("unit_price"));
            cleanItem.put("subtotal", item.get("line_total"));
            enrichedItems.add(cleanItem);
        }
        if (!productNames.isEmpty()) {
            result.put("productName", String.join(", ", productNames));
        }
        result.put("items", enrichedItems);
        List<Map<String, Object>> orderPayments = store.findWhere(payments, "order_id", orderId);
        if (!orderPayments.isEmpty()) {
            Map<String, Object> p = orderPayments.get(0);
            result.put("paymentMethod", p.get("method"));
            result.put("paymentAmount", p.get("amount"));
            result.put("paymentStatus", p.get("status"));
            if (p.get("paid_at") != null) {
                result.put("paidAt", p.get("paid_at"));
            }
        }
        result.put("payments", orderPayments);
        return result;
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    private static Object refName(DataStore store, EntityDef def, Object rawId) {
        if (!(rawId instanceof Number n)) {
            return null;
        }
        return store.findById(def, n.longValue()).map(r -> r.get("name")).orElse(null);
    }

    private static Long asLong(Object raw, String name) {
        if (raw == null || raw.toString().isBlank()) {
            throw new IllegalArgumentException(name + " is required");
        }
        try {
            return raw instanceof Number n ? Long.valueOf(n.longValue()) : Long.valueOf(raw.toString().trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(name + " must be a number");
        }
    }
}
