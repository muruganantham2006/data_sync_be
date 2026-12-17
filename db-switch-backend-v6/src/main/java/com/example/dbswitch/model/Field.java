package com.example.dbswitch.model;

/** One column / document field. ref = name of the entity this id points to (or null). */
public record Field(String name, FieldType type, boolean required, String ref) {
}
