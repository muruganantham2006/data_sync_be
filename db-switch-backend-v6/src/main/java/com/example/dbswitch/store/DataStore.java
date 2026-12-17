package com.example.dbswitch.store;

import com.example.dbswitch.model.Change;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.DbState;
import com.example.dbswitch.model.EntityDef;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * What the application needs from a production database. Rows are Map<String,Object> with canonical
 * Java types (see Coerce), so the same code works for every table and for both MySQL and MongoDB.
 */
public interface DataStore {

    /** Create tables / collections / indexes. */
    void init(List<EntityDef> defs);

    List<Map<String, Object>> findAll(EntityDef def);

    Optional<Map<String, Object>> findById(EntityDef def, long id);

    /** field may be "id" or any field of the entity. */
    List<Map<String, Object>> findWhere(EntityDef def, String field, Object value);

    /** Inserts and returns the generated id. */
    long insert(EntityDef def, Map<String, Object> values);

    /** Replaces all fields of an existing row. */
    void update(EntityDef def, long id, Map<String, Object> values);

    void delete(EntityDef def, long id);

    int count(EntityDef def);

    /** Atomically changes product stock. A negative delta fails (false) when stock would go below 0. */
    boolean adjustStock(long productId, int delta, LocalDateTime now);

    // ---- used by synchronization (explicit ids are kept) ----
    void upsertAll(EntityDef def, List<Map<String, Object>> rows);

    void deleteIds(EntityDef def, Collection<Long> ids);

    // ---- change log: every insert/update/delete/stock change made through this store is noted here ----
    /** Rows changed since the last successful switch (the only rows a switch needs to copy). */
    List<Change> readChanges();

    int countChanges();

    void clearChanges();

    // ---- remembers which database is live ----
    Optional<DbState> readState();

    void saveState(DbName live, long seq, LocalDateTime at);

    /** MySQL runs the work in a transaction. MongoDB (standalone) just runs it. */
    <T> T inTransaction(Supplier<T> work);
}
