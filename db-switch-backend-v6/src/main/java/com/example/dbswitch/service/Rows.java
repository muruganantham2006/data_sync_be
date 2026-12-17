package com.example.dbswitch.service;

import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.Field;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Objects;

/** Field by field comparison of rows coming from different database engines. */
final class Rows {

    private Rows() {
    }

    static boolean same(EntityDef def, Map<String, Object> a, Map<String, Object> b) {
        if (!Objects.equals(a.get("id"), b.get("id"))) {
            return false;
        }
        for (Field f : def.fields()) {
            Object x = a.get(f.name());
            Object y = b.get(f.name());
            if (x instanceof BigDecimal bx && y instanceof BigDecimal by) {
                if (bx.compareTo(by) != 0) {
                    return false;
                }
            } else if (!Objects.equals(x, y)) {
                return false;
            }
        }
        return true;
    }
}
