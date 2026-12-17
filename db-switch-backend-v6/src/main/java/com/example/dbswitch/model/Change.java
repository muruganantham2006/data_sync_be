package com.example.dbswitch.model;

/** One row that was added, edited (deleted = false) or removed (deleted = true) since the last switch. */
public record Change(String entity, long id, boolean deleted) {
}
