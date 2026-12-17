package com.example.dbswitch.model;

/** Production A runs on MySQL, Production B runs on MongoDB. */
public enum DbName {
    A("MySQL"), B("MongoDB");

    private final String engine;

    DbName(String engine) {
        this.engine = engine;
    }

    public String engine() {
        return engine;
    }

    public DbName other() {
        return this == A ? B : A;
    }

    public String label() {
        return "Production " + name() + " (" + engine + ")";
    }

    public static DbName parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Database name is required (A or B)");
        }
        String v = value.trim().toUpperCase();
        if (v.equals("A") || v.equals("B")) {
            return valueOf(v);
        }
        throw new IllegalArgumentException("Unknown database '" + value + "'. Use A or B");
    }
}
