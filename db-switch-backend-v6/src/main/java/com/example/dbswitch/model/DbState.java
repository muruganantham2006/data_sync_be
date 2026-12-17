package com.example.dbswitch.model;

/** Which database is live, remembered inside each database. */
public record DbState(DbName live, long seq) {
}
