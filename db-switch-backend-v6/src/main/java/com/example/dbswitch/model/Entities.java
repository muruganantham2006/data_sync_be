package com.example.dbswitch.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** All 13 tables/collections of the e-commerce system. */
public final class Entities {

    public static final List<EntityDef> ALL = List.of(
            e("categories", "Categories", s("name", true), s("description", false)),
            e("brands", "Brands", s("name", true), s("country", false)),
            e("suppliers", "Suppliers", s("name", true), s("email", false), s("phone", false), s("city", false)),
            e("products", "Products", s("sku", true), s("name", true), s("image_url", false), s("description", false),
                    d("price", true), i("stock", true), l("category_id", "categories", true),
                    l("brand_id", "brands", false), l("supplier_id", "suppliers", false),
                    b("active", true), t("updated_at")),
            e("customers", "Customers", s("name", true), s("email", true), s("phone", false),
                    s("city", false), t("created_at")),
            e("addresses", "Addresses", l("customer_id", "customers", true), s("line1", true),
                    s("city", true), s("state", false), s("pincode", false)),
            e("coupons", "Coupons", s("code", true), i("discount_percent", true), b("active", true),
                    t("valid_until")),
            e("orders", "Orders", l("customer_id", "customers", true), l("coupon_id", "coupons", false),
                    s("product_name", false), s("status", true), d("total_amount", true), t("created_at")),
            e("order_items", "Order items", l("order_id", "orders", true), l("product_id", "products", true),
                    i("quantity", true), d("unit_price", true), d("line_total", true)),
            e("payments", "Payments", l("order_id", "orders", true), s("method", true), d("amount", true),
                    s("status", true), t("paid_at")),
            e("shipments", "Shipments", l("order_id", "orders", true), s("carrier", true),
                    s("tracking_no", false), s("status", true), t("shipped_at")),
            e("reviews", "Reviews", l("product_id", "products", true), l("customer_id", "customers", true),
                    i("rating", true), s("comment", false), t("created_at")),
            e("inventory_movements", "Stock movements", l("product_id", "products", true),
                    i("change_qty", true), s("reason", true), t("created_at")));

    private static final Map<String, EntityDef> BY_NAME = new LinkedHashMap<>();

    static {
        for (EntityDef def : ALL) {
            BY_NAME.put(def.name(), def);
        }
    }

    private Entities() {
    }

    public static EntityDef get(String name) {
        EntityDef def = BY_NAME.get(name);
        if (def == null) {
            throw new Errors.NotFound("Unknown table '" + name + "'");
        }
        return def;
    }

    private static EntityDef e(String name, String label, Field... fields) {
        return new EntityDef(name, label, List.of(fields));
    }

    private static Field s(String n, boolean req) {
        return new Field(n, FieldType.STRING, req, null);
    }

    private static Field i(String n, boolean req) {
        return new Field(n, FieldType.INT, req, null);
    }

    private static Field d(String n, boolean req) {
        return new Field(n, FieldType.DECIMAL, req, null);
    }

    private static Field b(String n, boolean req) {
        return new Field(n, FieldType.BOOL, req, null);
    }

    private static Field t(String n) {
        return new Field(n, FieldType.DATETIME, false, null);
    }

    private static Field l(String n, String ref, boolean req) {
        return new Field(n, FieldType.LONG, req, ref);
    }
}
