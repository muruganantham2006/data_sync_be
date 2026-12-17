package com.example.dbswitch.model;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;

/** Turns loosely typed input (JSON numbers, strings) into the canonical Java types used everywhere. */
public final class Coerce {

    private Coerce() {
    }

    /** Canonical types: LONG=Long, INT=Integer, STRING=String, DECIMAL=BigDecimal(2), BOOL=Boolean, DATETIME=LocalDateTime. */
    public static Object value(Field f, Object raw) {
        if (raw == null || (raw instanceof String s && s.isBlank())) {
            return null;
        }
        try {
            switch (f.type()) {
                case LONG:
                    return raw instanceof Number n ? n.longValue() : Long.valueOf(raw.toString().trim());
                case INT:
                    return raw instanceof Number n ? n.intValue() : Integer.valueOf(raw.toString().trim());
                case STRING:
                    return raw.toString().trim();
                case DECIMAL:
                    return new BigDecimal(raw.toString().trim()).setScale(2, RoundingMode.HALF_UP);
                case BOOL:
                    if (raw instanceof Boolean bool) {
                        return bool;
                    }
                    if (raw instanceof Number n) {
                        return n.intValue() != 0;
                    }
                    String v = raw.toString().trim();
                    return v.equalsIgnoreCase("true") || v.equals("1") || v.equalsIgnoreCase("on");
                case DATETIME:
                    if (raw instanceof LocalDateTime ldt) {
                        return ldt.withNano(0);
                    }
                    return LocalDateTime.parse(raw.toString().trim().replace(' ', 'T')).withNano(0);
                default:
                    return raw;
            }
        } catch (NumberFormatException | DateTimeParseException e) {
            throw new IllegalArgumentException("Invalid value for " + f.name() + ": " + raw);
        }
    }

    /** Only keys present in raw are included (so it can be used for partial updates). */
    public static Map<String, Object> row(EntityDef def, Map<String, Object> raw) {
        Map<String, Object> row = new LinkedHashMap<>();
        if (raw.get("id") != null) {
            Object id = value(new Field("id", FieldType.LONG, true, null), raw.get("id"));
            row.put("id", id);
        }
        for (Field f : def.fields()) {
            if (raw.containsKey(f.name())) {
                row.put(f.name(), value(f, raw.get(f.name())));
            }
        }
        return row;
    }
}
