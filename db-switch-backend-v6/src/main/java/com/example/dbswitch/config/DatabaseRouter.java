package com.example.dbswitch.config;

import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.DbState;
import com.example.dbswitch.store.DataStore;
import com.example.dbswitch.store.MongoDataStore;
import com.example.dbswitch.store.MySqlDataStore;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * Production A = MySQL, Production B = MongoDB. Knows which one is LIVE.
 * The live choice is remembered inside both databases, so a restart never goes
 * back to a stale one.
 */
@Component
public class DatabaseRouter {

    private final Map<DbName, DataStore> stores = new EnumMap<>(DbName.class);
    private volatile DbName active = DbName.A;
    private long switchSeq = 0;

    public DatabaseRouter(MySqlDataStore mysql, MongoDataStore mongo) {
        stores.put(DbName.A, mysql);
        stores.put(DbName.B, mongo);
    }

    public DbName getActive() {
        return active;
    }

    public DataStore store(DbName name) {
        return stores.get(name);
    }

    public DataStore activeStore() {
        return stores.get(active);
    }

    /** Called once at startup after the tables/collections exist. */
    public synchronized void initializeActive(DbName preferred) {
        DbName chosen = preferred;
        long seq = 0;
        boolean found = false;
        for (DbName name : DbName.values()) {
            Optional<DbState> saved = stores.get(name).readState();
            if (saved.isPresent() && (!found || saved.get().seq() > seq)) {
                seq = saved.get().seq();
                chosen = saved.get().live();
                found = true;
            }
        }
        this.switchSeq = seq;
        this.active = chosen;
        saveEverywhere(chosen, seq);
    }

    /** Make the given database LIVE and remember it in both databases. */
    public synchronized void setActive(DbName target) {
        long next = switchSeq + 1;
        saveEverywhere(target, next);
        this.switchSeq = next;
        this.active = target;
    }

    private void saveEverywhere(DbName live, long seq) {
        LocalDateTime now = LocalDateTime.now().withNano(0);
        for (DataStore store : stores.values()) {
            store.saveState(live, seq, now);
        }
    }
}
