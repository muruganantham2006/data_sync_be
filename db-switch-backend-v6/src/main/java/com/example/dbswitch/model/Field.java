package com.example.dbswitch.model;

public record Field(String name, FieldType type, boolean required, String ref) {
}
