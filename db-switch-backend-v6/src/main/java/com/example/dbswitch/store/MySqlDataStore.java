package com.example.dbswitch.store;

import com.example.dbswitch.model.Change;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.DbState;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.Field;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.RoundingMode;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

@Component
public class MySqlDataStore implements DataStore {

    private static final String STATE_DDL = """
            CREATE TABLE IF NOT EXISTS app_state (
                id INT NOT NULL PRIMARY KEY,
                active_db VARCHAR(1) NOT NULL,
                switch_seq BIGINT NOT NULL,
                switched_at DATETIME NOT NULL
            )""";

    private static final String CHANGES_DDL = """
            CREATE TABLE IF NOT EXISTS sync_changes (
                entity VARCHAR(64) NOT NULL,
                row_id BIGINT NOT NULL,
                op VARCHAR(10) NOT NULL,
                changed_at DATETIME NOT NULL,
                PRIMARY KEY (entity, row_id)
            )""";

    private final JdbcTemplate jt;
    private final TransactionTemplate tx;

    public MySqlDataStore(JdbcTemplate jt, PlatformTransactionManager transactionManager) {
        this.jt = jt;
        this.tx = new TransactionTemplate(transactionManager);
    }

    // ---- helpers ----
    private static String q(String name) {
        return "`" + name + "`";
    }

    private static String fieldCols(EntityDef def) {
        return def.fields().stream().map(f -> q(f.name())).collect(Collectors.joining(", "));
    }

    private static String allCols(EntityDef def) {
        return q("id") + ", " + fieldCols(def);
    }

    private static String marks(int n) {
        return "?" + ", ?".repeat(Math.max(0, n - 1));
    }

    private static String sqlType(Field f) {
        switch (f.type()) {
            case LONG:
                return "BIGINT";
            case INT:
                return "INT";
            case DECIMAL:
                return "DECIMAL(12,2)";
            case BOOL:
                return "TINYINT(1)";
            case DATETIME:
                return "DATETIME";
            default:
                return "VARCHAR(1000)";
        }
    }

    private static Object sqlValue(Object v) {
        return v instanceof LocalDateTime ldt ? Timestamp.valueOf(ldt) : v;
    }

    private static Object[] fieldArgs(EntityDef def, Map<String, Object> row) {
        Object[] args = new Object[def.fields().size()];
        for (int i = 0; i < args.length; i++) {
            args[i] = sqlValue(row.get(def.fields().get(i).name()));
        }
        return args;
    }

    private static Object read(ResultSet rs, Field f) throws SQLException {
        String n = f.name();
        switch (f.type()) {
            case LONG: {
                long v = rs.getLong(n);
                return rs.wasNull() ? null : Long.valueOf(v);
            }
            case INT: {
                int v = rs.getInt(n);
                return rs.wasNull() ? null : Integer.valueOf(v);
            }
            case DECIMAL: {
                java.math.BigDecimal v = rs.getBigDecimal(n);
                return v == null ? null : v.setScale(2, RoundingMode.HALF_UP);
            }
            case BOOL: {
                boolean v = rs.getBoolean(n);
                return rs.wasNull() ? null : Boolean.valueOf(v);
            }
            case DATETIME: {
                Timestamp v = rs.getTimestamp(n);
                return v == null ? null : v.toLocalDateTime();
            }
            default:
                return rs.getString(n);
        }
    }

    private static RowMapper<Map<String, Object>> mapper(EntityDef def) {
        return (rs, i) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", rs.getLong("id"));
            for (Field f : def.fields()) {
                row.put(f.name(), read(rs, f));
            }
            return row;
        };
    }

    // ---- schema ----
    @Override
    public void init(List<EntityDef> defs) {
        for (EntityDef def : defs) {
            StringBuilder sb = new StringBuilder("CREATE TABLE IF NOT EXISTS ").append(q(def.name()))
                    .append(" (`id` BIGINT NOT NULL AUTO_INCREMENT PRIMARY KEY");
            for (Field f : def.fields()) {
                sb.append(", ").append(q(f.name())).append(' ').append(sqlType(f))
                        .append(f.required() ? " NOT NULL" : " NULL");
            }
            for (Field f : def.fields()) {
                if (f.ref() != null) {
                    sb.append(", KEY ").append(q("idx_" + def.name() + "_" + f.name()))
                            .append(" (").append(q(f.name())).append(')');
                }
            }
            sb.append(')');
            jt.execute(sb.toString());
            verifyColumns(def);
        }
        jt.execute(STATE_DDL);
        jt.execute(CHANGES_DDL);
        backfillOrderProductNames();
    }

    private void backfillOrderProductNames() {
        jt.update("""
                UPDATE `orders` o
                SET `product_name` = (
                    SELECT GROUP_CONCAT(p.`name` ORDER BY oi.`id` SEPARATOR ', ')
                    FROM `order_items` oi
                    JOIN `products` p ON p.`id` = oi.`product_id`
                    WHERE oi.`order_id` = o.`id`
                )
                WHERE o.`product_name` IS NULL""");
    }

    private void refreshOrderProductName(long orderId, boolean recordChange) {
        jt.update("""
                UPDATE `orders` o
                SET `product_name` = (
                    SELECT GROUP_CONCAT(p.`name` ORDER BY oi.`id` SEPARATOR ', ')
                    FROM `order_items` oi
                    JOIN `products` p ON p.`id` = oi.`product_id`
                    WHERE oi.`order_id` = o.`id`
                )
                WHERE o.`id` = ?""", orderId);
        if (recordChange) {
            record("orders", orderId, false);
        }
    }

    /** Stops the app with a clear message when an older version left tables with a different structure. */
    private void verifyColumns(EntityDef def) {
        List<String> actual = jt.queryForList(
                "SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = ?",
                String.class, def.name());
        Set<String> have = new HashSet<>();
        for (String c : actual) {
            have.add(c.toLowerCase());
        }
        Set<String> expected = new LinkedHashSet<>();
        expected.add("id");
        for (Field f : def.fields()) {
            expected.add(f.name());
        }
        Set<String> missing = new LinkedHashSet<>(expected);
        missing.removeAll(have);
        Set<String> unexpected = new LinkedHashSet<>(have);
        unexpected.removeAll(expected);
        // a new OPTIONAL column (for example a product picture) is added automatically, existing data is kept
        if (unexpected.isEmpty() && !missing.isEmpty() && missing.stream().allMatch(n -> {
            Field f = def.field(n);
            return f != null && !f.required();
        })) {
            for (String n : missing) {
                jt.execute("ALTER TABLE " + q(def.name()) + " ADD COLUMN " + q(n) + " " + sqlType(def.field(n)) + " NULL");
            }
            return;
        }
        if (!missing.isEmpty() || !unexpected.isEmpty()) {
            String database = jt.queryForObject("SELECT DATABASE()", String.class);
            throw new IllegalStateException("MySQL table '" + def.name() + "' in database '" + database
                    + "' has an OLD structure (missing columns: " + missing + ", unexpected columns: "
                    + unexpected + "). This version uses a new schema. In MySQL run:  DROP DATABASE "
                    + database + ";  then start the app again.");
        }
    }

    // ---- reads ----
    @Override
    public List<Map<String, Object>> findAll(EntityDef def) {
        return jt.query("SELECT " + allCols(def) + " FROM " + q(def.name()) + " ORDER BY `id`", mapper(def));
    }

    @Override
    public Optional<Map<String, Object>> findById(EntityDef def, long id) {
        return jt.query("SELECT " + allCols(def) + " FROM " + q(def.name()) + " WHERE `id` = ?",
                mapper(def), id).stream().findFirst();
    }

    @Override
    public List<Map<String, Object>> findWhere(EntityDef def, String field, Object value) {
        if (!field.equals("id") && def.field(field) == null) {
            throw new IllegalArgumentException("Unknown field " + field);
        }
        return jt.query("SELECT " + allCols(def) + " FROM " + q(def.name()) + " WHERE " + q(field)
                + " = ? ORDER BY `id`", mapper(def), sqlValue(value));
    }

    @Override
    public int count(EntityDef def) {
        Integer c = jt.queryForObject("SELECT COUNT(*) FROM " + q(def.name()), Integer.class);
        return c == null ? 0 : c;
    }

    // ---- writes ----
    @Override
    public long insert(EntityDef def, Map<String, Object> values) {
        String sql = "INSERT INTO " + q(def.name()) + " (" + fieldCols(def) + ") VALUES ("
                + marks(def.fields().size()) + ")";
        Object[] args = fieldArgs(def, values);
        KeyHolder keys = new GeneratedKeyHolder();
        jt.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
            for (int i = 0; i < args.length; i++) {
                ps.setObject(i + 1, args[i]);
            }
            return ps;
        }, keys);
        long id = keys.getKey().longValue();
        record(def.name(), id, false);
        if (def.name().equals("order_items") && values.get("order_id") instanceof Number n) {
            refreshOrderProductName(n.longValue(), true);
        }
        return id;
    }

    @Override
    public void update(EntityDef def, long id, Map<String, Object> values) {
        Long prevOrderId = def.name().equals("order_items")
                ? findById(def, id).map(r -> (Long) r.get("order_id")).orElse(null)
                : null;
        String sets = def.fields().stream().map(f -> q(f.name()) + " = ?").collect(Collectors.joining(", "));
        Object[] fieldArgs = fieldArgs(def, values);
        Object[] args = new Object[fieldArgs.length + 1];
        System.arraycopy(fieldArgs, 0, args, 0, fieldArgs.length);
        args[fieldArgs.length] = id;
        jt.update("UPDATE " + q(def.name()) + " SET " + sets + " WHERE `id` = ?", args);
        record(def.name(), id, false);
        if (def.name().equals("order_items")) {
            if (values.get("order_id") instanceof Number n) {
                long newOrderId = n.longValue();
                refreshOrderProductName(newOrderId, true);
                if (prevOrderId != null && prevOrderId.longValue() != newOrderId) {
                    refreshOrderProductName(prevOrderId, true);
                }
            }
        }
    }

    @Override
    public void delete(EntityDef def, long id) {
        Long prevOrderId = def.name().equals("order_items")
                ? findById(def, id).map(r -> (Long) r.get("order_id")).orElse(null)
                : null;
        jt.update("DELETE FROM " + q(def.name()) + " WHERE `id` = ?", id);
        record(def.name(), id, true);
        if (prevOrderId != null) {
            refreshOrderProductName(prevOrderId, true);
        }
    }

    @Override
    public boolean adjustStock(long productId, int delta, LocalDateTime now) {
        boolean changed = jt.update("UPDATE `products` SET `stock` = `stock` + ?, `updated_at` = ? "
                + "WHERE `id` = ? AND `stock` + ? >= 0", delta, Timestamp.valueOf(now), productId, delta) > 0;
        if (changed) {
            record("products", productId, false);
        }
        return changed;
    }

    // ---- change log ----
    private void record(String entity, long id, boolean deleted) {
        jt.update("INSERT INTO sync_changes (entity, row_id, op, changed_at) VALUES (?, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE op = VALUES(op), changed_at = VALUES(changed_at)",
                entity, id, deleted ? "DELETE" : "SAVE", Timestamp.valueOf(LocalDateTime.now().withNano(0)));
    }

    @Override
    public List<Change> readChanges() {
        return jt.query("SELECT entity, row_id, op FROM sync_changes ORDER BY changed_at, entity, row_id",
                (rs, i) -> new Change(rs.getString(1), rs.getLong(2), "DELETE".equals(rs.getString(3))));
    }

    @Override
    public int countChanges() {
        Integer c = jt.queryForObject("SELECT COUNT(*) FROM sync_changes", Integer.class);
        return c == null ? 0 : c;
    }

    @Override
    public void clearChanges() {
        jt.update("DELETE FROM sync_changes");
    }

    // ---- synchronization ----
    @Override
    public void upsertAll(EntityDef def, List<Map<String, Object>> rows) {
        if (rows.isEmpty()) {
            return;
        }
        String updates = def.fields().stream().map(f -> q(f.name()) + " = VALUES(" + q(f.name()) + ")")
                .collect(Collectors.joining(", "));
        String sql = "INSERT INTO " + q(def.name()) + " (" + allCols(def) + ") VALUES ("
                + marks(def.fields().size() + 1) + ") ON DUPLICATE KEY UPDATE " + updates;
        List<Object[]> batch = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Object[] fieldArgs = fieldArgs(def, row);
            Object[] args = new Object[fieldArgs.length + 1];
            args[0] = row.get("id");
            System.arraycopy(fieldArgs, 0, args, 1, fieldArgs.length);
            batch.add(args);
        }
        jt.batchUpdate(sql, batch);
    }

    @Override
    public void deleteIds(EntityDef def, Collection<Long> ids) {
        if (ids.isEmpty()) {
            return;
        }
        List<Object[]> batch = new ArrayList<>();
        for (Long id : ids) {
            batch.add(new Object[]{id});
        }
        jt.batchUpdate("DELETE FROM " + q(def.name()) + " WHERE `id` = ?", batch);
    }

    // ---- state ----
    @Override
    public Optional<DbState> readState() {
        List<DbState> rows = jt.query("SELECT active_db, switch_seq FROM app_state WHERE id = 1",
                (rs, i) -> new DbState(DbName.parse(rs.getString(1)), rs.getLong(2)));
        return rows.stream().findFirst();
    }

    @Override
    public void saveState(DbName live, long seq, LocalDateTime at) {
        jt.update("INSERT INTO app_state (id, active_db, switch_seq, switched_at) VALUES (1, ?, ?, ?) "
                        + "ON DUPLICATE KEY UPDATE active_db = VALUES(active_db), "
                        + "switch_seq = VALUES(switch_seq), switched_at = VALUES(switched_at)",
                live.name(), seq, Timestamp.valueOf(at));
    }

    @Override
    public <T> T inTransaction(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }
}
