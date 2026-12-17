package com.example.dbswitch.store;

import org.bson.types.ObjectId;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * MongoDB keeps one human-readable document per order in the `orders` collection with an ObjectId _id
 * (no numeric/Long ids anywhere in `orders`):
 * { _id: ObjectId(...), customerName, email, phone, city, productName,
 *   items: [{sku, productName, image_url, description, stock, active, updated_at, categoryName, brandName, supplierName, quantity, price, subtotal}],
 *   totalAmount, orderStatus, createdAt, paymentMethod, paymentAmount, paymentStatus, ... }.
 * Technical relational ids (order id, orderOid, customerId, couponId, itemId, productId, paymentId)
 * are kept separately in `order_refs` and `id_refs` so rows can be synced back to MySQL cleanly.
 */
final class OrderDocs {

    /** Entities that live inside the order document in MongoDB. */
    static final Set<String> VIRTUAL = Set.of("orders", "order_items", "payments");

    private static final String[] PAYMENT_KEYS = {"paymentId", "paymentMethod", "paymentAmount", "paymentStatus", "paidAt"};

    private OrderDocs() {
    }

    // ---------- build / change a document ----------
    static Map<String, Object> newOrder(ObjectId oid, Map<String, Object> row,
                                        Map<String, Object> customer, String couponCode) {
        Map<String, Object> fields = new LinkedHashMap<>();
        applyOrderFields(fields, row, customer, couponCode);
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("_id", oid);
        for (String key : new String[]{"customerName", "email", "phone", "city", "couponCode"}) {
            if (fields.containsKey(key)) {
                doc.put(key, fields.get(key));
            }
        }
        doc.put("items", new ArrayList<Map<String, Object>>());
        for (String key : new String[]{"totalAmount", "orderStatus", "createdAt"}) {
            doc.put(key, fields.get(key));
        }
        return doc;
    }

    static Map<String, Object> newOrderRef(ObjectId oid, Map<String, Object> row) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("_id", mongoInt(row.get("id")));
        ref.put("orderOid", oid);
        applyOrderRefFields(ref, row);
        ref.put("items", new ArrayList<Map<String, Object>>());
        return ref;
    }

    /** Placeholder for an order whose own row has not arrived yet (used while copying from MySQL). */
    static Map<String, Object> stub(ObjectId oid) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("_id", oid);
        doc.put("items", new ArrayList<Map<String, Object>>());
        return doc;
    }

    static Map<String, Object> stubRef(long id, ObjectId oid) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("_id", mongoInt(id));
        ref.put("orderOid", oid);
        ref.put("items", new ArrayList<Map<String, Object>>());
        return ref;
    }

    /** Sets the order's own fields and updates its relational refs. Items and payment are left alone. */
    static void applyOrder(Map<String, Object> doc, Map<String, Object> ref, Map<String, Object> row,
                           Map<String, Object> customer, String couponCode) {
        applyOrderFields(doc, row, customer, couponCode);
        applyOrderRefFields(ref, row);
    }

    private static void applyOrderFields(Map<String, Object> doc, Map<String, Object> row,
                                         Map<String, Object> customer, String couponCode) {
        doc.remove("orderId");
        doc.remove("customerId");
        doc.remove("couponId");
        if (customer != null) {
            putIfNotNull(doc, "customerName", customer.get("name"));
            putIfNotNull(doc, "email", customer.get("email"));
            putIfNotNull(doc, "phone", customer.get("phone"));
            putIfNotNull(doc, "city", customer.get("city"));
        }
        if (couponCode == null || couponCode.isBlank()) {
            doc.remove("couponCode");
        } else {
            doc.put("couponCode", couponCode);
        }
        if (row.get("product_name") != null && items(doc).isEmpty()) {
            doc.put("productName", row.get("product_name").toString());
        }
        doc.put("totalAmount", row.get("total_amount"));
        doc.put("orderStatus", row.get("status"));
        doc.put("createdAt", row.get("created_at"));
    }

    private static void applyOrderRefFields(Map<String, Object> ref, Map<String, Object> row) {
        ref.put("customerId", mongoInt(row.get("customer_id")));
        if (row.get("coupon_id") == null) {
            ref.remove("couponId");
        } else {
            ref.put("couponId", mongoInt(row.get("coupon_id")));
        }
    }

    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> items(Map<String, Object> doc) {
        return (List<Map<String, Object>>) doc.computeIfAbsent("items", k -> new ArrayList<Map<String, Object>>());
    }

    static void putItem(Map<String, Object> doc, Map<String, Object> ref,
                        Map<String, Object> row, Map<String, Object> productDetails) {
        Map<String, Object> item = buildCleanItem(productDetails, null,
                row.get("quantity"), row.get("unit_price"), row.get("line_total"));

        Map<String, Object> itemRef = new LinkedHashMap<>();
        itemRef.put("itemId", mongoInt(row.get("id")));
        itemRef.put("productId", mongoInt(row.get("product_id")));

        List<Map<String, Object>> docList = items(doc);
        List<Map<String, Object>> refList = items(ref);
        Long targetItemId = lng(itemRef.get("itemId"));
        for (int i = 0; i < refList.size(); i++) {
            if (targetItemId.equals(lng(refList.get(i).get("itemId")))) {
                refList.set(i, itemRef);
                if (i < docList.size()) {
                    docList.set(i, item);
                } else {
                    docList.add(item);
                }
                syncTopLevelProductName(doc);
                return;
            }
        }
        refList.add(itemRef);
        docList.add(item);
        syncTopLevelProductName(doc);
    }

    private static void syncTopLevelProductName(Map<String, Object> doc) {
        List<String> names = new ArrayList<>();
        for (Map<String, Object> it : items(doc)) {
            Object pn = it.get("productName");
            if (pn != null && !pn.toString().isBlank()) {
                names.add(pn.toString());
            }
        }
        if (names.isEmpty()) {
            doc.remove("productName");
        } else {
            doc.put("productName", String.join(", ", names));
        }
    }

    static Map<String, Object> buildCleanItem(Map<String, Object> productDetails, Object fallbackProductName,
                                              Object quantity, Object price, Object subtotal) {
        Map<String, Object> item = new LinkedHashMap<>();
        if (productDetails != null) {
            putIfNotNull(item, "sku", productDetails.get("sku"));
            putIfNotNull(item, "productName", productDetails.get("name"));
            putIfNotNull(item, "image_url", productDetails.get("image_url"));
            putIfNotNull(item, "description", productDetails.get("description"));
            putIfNotNull(item, "stock", productDetails.get("stock"));
            putIfNotNull(item, "active", productDetails.get("active"));
            putIfNotNull(item, "updated_at", productDetails.get("updated_at"));
            putIfNotNull(item, "categoryName", productDetails.get("categoryName"));
            putIfNotNull(item, "brandName", productDetails.get("brandName"));
            putIfNotNull(item, "supplierName", productDetails.get("supplierName"));
        } else if (fallbackProductName != null) {
            item.put("productName", fallbackProductName);
        }
        item.put("quantity", intVal(quantity));
        item.put("price", price);
        item.put("subtotal", subtotal);
        return item;
    }

    static boolean removeItem(Map<String, Object> doc, Map<String, Object> ref, long itemId) {
        List<Map<String, Object>> refList = items(ref);
        List<Map<String, Object>> docList = items(doc);
        for (int i = 0; i < refList.size(); i++) {
            if (Long.valueOf(itemId).equals(lng(refList.get(i).get("itemId")))) {
                refList.remove(i);
                if (i < docList.size()) {
                    docList.remove(i);
                }
                syncTopLevelProductName(doc);
                return true;
            }
        }
        boolean removed = docList.removeIf(it -> Long.valueOf(itemId).equals(lng(it.get("itemId"))));
        if (removed) {
            syncTopLevelProductName(doc);
        }
        return removed;
    }

    static void setPayment(Map<String, Object> doc, Map<String, Object> ref, Map<String, Object> row) {
        doc.remove("paymentId");
        doc.put("paymentMethod", row.get("method"));
        doc.put("paymentAmount", row.get("amount"));
        doc.put("paymentStatus", row.get("status"));
        if (row.get("paid_at") == null) {
            doc.remove("paidAt");
        } else {
            doc.put("paidAt", row.get("paid_at"));
        }
        ref.put("paymentId", mongoInt(row.get("id")));
    }

    static void clearPayment(Map<String, Object> doc, Map<String, Object> ref) {
        for (String key : PAYMENT_KEYS) {
            doc.remove(key);
        }
        ref.remove("paymentId");
    }

    static boolean needsMigration(Map<String, Object> doc, Map<String, Object> ref) {
        if (!(doc.get("_id") instanceof ObjectId)) {
            return true;
        }
        if (ref == null || !(ref.get("orderOid") instanceof ObjectId)) {
            return true;
        }
        if (doc.containsKey("orderId") || doc.containsKey("customerId") || doc.containsKey("couponId")
                || doc.containsKey("paymentId")) {
            return true;
        }
        List<Map<String, Object>> docItems = items(doc);
        if (!docItems.isEmpty() && !doc.containsKey("productName")) {
            return true;
        }
        for (Map<String, Object> item : docItems) {
            if (item.containsKey("itemId") || item.containsKey("productId")
                    || item.get("quantity") instanceof Long
                    || !item.containsKey("sku")
                    || !item.containsKey("stock")
                    || !item.containsKey("active")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Converts an existing `orders` document into a clean `orders` document (with ObjectId _id,
     * full product & customer details, and no numeric id fields) plus matching `order_refs`.
     */
    static MigrationPair migrateOrder(long orderId, ObjectId oid, Map<String, Object> doc, Map<String, Object> existingRef,
                                      Function<Map<String, Object>, Map<String, Object>> customerLookup,
                                      Function<Long, String> couponCodeLookup,
                                      Function<String, Long> productIdLookup,
                                      Function<Long, Map<String, Object>> productDetailsLookup) {
        Map<String, Object> ref = existingRef != null ? new LinkedHashMap<>(existingRef) : new LinkedHashMap<>();
        ref.put("_id", mongoInt(orderId));
        ref.put("orderOid", oid);

        Long customerId = lng(ref.get("customerId"));
        if (customerId == null) {
            customerId = lng(doc.get("customerId"));
        }
        Map<String, Object> customer = customerLookup.apply(doc);
        if (customerId == null && customer != null) {
            customerId = lng(customer.get("id"));
        }
        if (customerId != null) {
            ref.put("customerId", mongoInt(customerId));
        }

        Long couponId = lng(ref.get("couponId"));
        if (couponId == null) {
            couponId = lng(doc.get("couponId"));
        }
        if (couponId != null) {
            ref.put("couponId", mongoInt(couponId));
        } else {
            ref.remove("couponId");
        }

        Long paymentId = lng(ref.get("paymentId"));
        if (paymentId == null) {
            paymentId = lng(doc.get("paymentId"));
        }
        if (paymentId != null) {
            ref.put("paymentId", mongoInt(paymentId));
        } else {
            ref.remove("paymentId");
        }

        List<Map<String, Object>> oldItems = items(doc);
        List<Map<String, Object>> oldRefItems = existingRef == null ? List.of() : items(existingRef);
        List<Map<String, Object>> cleanItems = new ArrayList<>();
        List<Map<String, Object>> cleanRefItems = new ArrayList<>();
        for (int i = 0; i < oldItems.size(); i++) {
            Map<String, Object> it = oldItems.get(i);
            Map<String, Object> prevRef = i < oldRefItems.size() ? oldRefItems.get(i) : null;

            Long itemId = prevRef != null ? lng(prevRef.get("itemId")) : null;
            if (itemId == null) {
                itemId = lng(it.get("itemId"));
            }
            Long productId = prevRef != null ? lng(prevRef.get("productId")) : null;
            if (productId == null) {
                productId = lng(it.get("productId"));
            }
            if (productId == null && it.get("productName") != null) {
                productId = productIdLookup.apply(it.get("productName").toString());
            }

            Map<String, Object> productDetails = productId != null ? productDetailsLookup.apply(productId) : null;
            cleanItems.add(buildCleanItem(productDetails, it.get("productName"),
                    it.get("quantity"), it.get("price"), it.get("subtotal")));

            Map<String, Object> cleanItemRef = new LinkedHashMap<>();
            if (itemId != null) {
                cleanItemRef.put("itemId", mongoInt(itemId));
            }
            if (productId != null) {
                cleanItemRef.put("productId", mongoInt(productId));
            }
            cleanRefItems.add(cleanItemRef);
        }
        ref.put("items", cleanRefItems);

        Map<String, Object> cleanDoc = new LinkedHashMap<>();
        cleanDoc.put("_id", oid);
        putIfNotNull(cleanDoc, "customerName",
                doc.get("customerName") != null ? doc.get("customerName") : (customer != null ? customer.get("name") : null));
        putIfNotNull(cleanDoc, "email",
                doc.get("email") != null ? doc.get("email") : (customer != null ? customer.get("email") : null));
        putIfNotNull(cleanDoc, "phone",
                doc.get("phone") != null ? doc.get("phone") : (customer != null ? customer.get("phone") : null));
        putIfNotNull(cleanDoc, "city",
                doc.get("city") != null ? doc.get("city") : (customer != null ? customer.get("city") : null));
        String couponCode = doc.get("couponCode") != null ? doc.get("couponCode").toString()
                : (couponId != null ? couponCodeLookup.apply(couponId) : null);
        if (couponCode != null && !couponCode.isBlank()) {
            cleanDoc.put("couponCode", couponCode);
        }
        cleanDoc.put("items", cleanItems);
        syncTopLevelProductName(cleanDoc);
        cleanDoc.put("totalAmount", doc.get("totalAmount"));
        cleanDoc.put("orderStatus", doc.get("orderStatus"));
        cleanDoc.put("createdAt", doc.get("createdAt"));
        if (doc.get("paymentMethod") != null) {
            cleanDoc.put("paymentMethod", doc.get("paymentMethod"));
            cleanDoc.put("paymentAmount", doc.get("paymentAmount"));
            cleanDoc.put("paymentStatus", doc.get("paymentStatus"));
            if (doc.get("paidAt") != null) {
                cleanDoc.put("paidAt", doc.get("paidAt"));
            }
        }
        return new MigrationPair(cleanDoc, ref);
    }

    record MigrationPair(Map<String, Object> doc, Map<String, Object> ref) {
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, value);
        }
    }

    // ---------- read a document as relational rows ----------
    static Long orderId(Map<String, Object> doc, Map<String, Object> ref) {
        if (ref != null && ref.get("_id") != null) {
            return lng(ref.get("_id"));
        }
        Object rawId = doc.get("_id");
        return rawId instanceof Number ? lng(rawId) : null;
    }

    static Map<String, Object> orderRow(Map<String, Object> doc, Map<String, Object> ref,
                                        Long fallbackCustomerId, Long fallbackCouponId) {
        Long customerId = ref != null && ref.get("customerId") != null ? lng(ref.get("customerId"))
                : (doc.get("customerId") != null ? lng(doc.get("customerId")) : fallbackCustomerId);
        Long couponId = ref != null && ref.get("couponId") != null ? lng(ref.get("couponId"))
                : (doc.get("couponId") != null ? lng(doc.get("couponId")) : fallbackCouponId);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", orderId(doc, ref));
        row.put("customer_id", customerId);
        row.put("coupon_id", couponId);
        row.put("product_name", doc.get("productName") == null ? null : doc.get("productName").toString());
        row.put("status", doc.get("orderStatus") == null ? null : doc.get("orderStatus").toString());
        row.put("total_amount", money(doc.get("totalAmount")));
        row.put("created_at", time(doc.get("createdAt")));
        return row;
    }

    static List<Map<String, Object>> itemRows(Map<String, Object> doc, Map<String, Object> ref,
                                              Function<String, Long> productIdLookup) {
        Long oid = orderId(doc, ref);
        List<Map<String, Object>> docItems = items(doc);
        List<Map<String, Object>> refItems = ref == null ? List.of() : items(ref);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < docItems.size(); i++) {
            Map<String, Object> item = docItems.get(i);
            Map<String, Object> itemRef = i < refItems.size() ? refItems.get(i) : null;
            Long itemId = itemRef != null && itemRef.get("itemId") != null ? lng(itemRef.get("itemId"))
                    : lng(item.get("itemId"));
            Long productId = itemRef != null && itemRef.get("productId") != null ? lng(itemRef.get("productId"))
                    : (item.get("productId") != null ? lng(item.get("productId"))
                    : (item.get("productName") != null ? productIdLookup.apply(item.get("productName").toString()) : null));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", itemId);
            row.put("order_id", oid);
            row.put("product_id", productId);
            row.put("quantity", intVal(item.get("quantity")));
            row.put("unit_price", money(item.get("price")));
            row.put("line_total", money(item.get("subtotal")));
            rows.add(row);
        }
        return rows;
    }

    /** Null when the order has no payment yet. */
    static Map<String, Object> paymentRow(Map<String, Object> doc, Map<String, Object> ref) {
        Long paymentId = ref != null && ref.get("paymentId") != null ? lng(ref.get("paymentId"))
                : lng(doc.get("paymentId"));
        if (paymentId == null) {
            return null;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", paymentId);
        row.put("order_id", orderId(doc, ref));
        row.put("method", doc.get("paymentMethod") == null ? null : doc.get("paymentMethod").toString());
        row.put("amount", money(doc.get("paymentAmount")));
        row.put("status", doc.get("paymentStatus") == null ? null : doc.get("paymentStatus").toString());
        row.put("paid_at", time(doc.get("paidAt")));
        return row;
    }

    // ---------- value helpers ----------
    static boolean fitsInt(long v) {
        return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE;
    }

    static Number mongoInt(long v) {
        if (fitsInt(v)) {
            return Integer.valueOf((int) v);
        }
        return Long.valueOf(v);
    }

    static Number mongoInt(Object v) {
        if (v == null) {
            return null;
        }
        return mongoInt(((Number) v).longValue());
    }

    static Integer intVal(Object v) {
        return v == null ? null : Integer.valueOf(((Number) v).intValue());
    }

    static Long lng(Object v) {
        return v instanceof Number n ? Long.valueOf(n.longValue()) : null;
    }

    static BigDecimal money(Object v) {
        if (v == null) {
            return null;
        }
        BigDecimal bd = v instanceof BigDecimal b ? b : new BigDecimal(v.toString());
        return bd.setScale(2, RoundingMode.HALF_UP);
    }

    static LocalDateTime time(Object v) {
        if (v == null) {
            return null;
        }
        return v instanceof LocalDateTime t ? t : LocalDateTime.parse(v.toString());
    }
}
