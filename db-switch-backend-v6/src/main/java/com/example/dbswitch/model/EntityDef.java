package com.example.dbswitch.model;

import java.util.List;

/** Describes one table (MySQL) / collection (MongoDB). The id column is implicit. */
public record EntityDef(String name, String label, List<Field> fields) {

    public Field field(String fieldName) {
        for (Field f : fields) {
            if (f.name().equals(fieldName)) {
                return f;
            }
        }
        return null;
    }
}
