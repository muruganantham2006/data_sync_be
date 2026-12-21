package com.example.dbswitch.model;

import java.util.List;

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
