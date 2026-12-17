package com.example.dbswitch.web;

import com.example.dbswitch.config.DatabaseRouter;
import com.example.dbswitch.model.DbName;
import com.example.dbswitch.model.Entities;
import com.example.dbswitch.model.EntityDef;
import com.example.dbswitch.model.SwitchModels.SwitchResult;
import com.example.dbswitch.service.DatabaseSwitchService;
import com.example.dbswitch.service.EntityService;
import com.example.dbswitch.service.OrderService;
import com.example.dbswitch.service.WriteGate;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final DatabaseRouter router;
    private final EntityService entityService;
    private final OrderService orderService;
    private final DatabaseSwitchService switchService;
    private final WriteGate gate;

    public ApiController(DatabaseRouter router, EntityService entityService, OrderService orderService,
                         DatabaseSwitchService switchService, WriteGate gate) {
        this.router = router;
        this.entityService = entityService;
        this.orderService = orderService;
        this.switchService = switchService;
        this.gate = gate;
    }

    /** Describes all tables and fields (the frontend builds its forms from this). */
    @GetMapping("/meta")
    public List<EntityDef> meta() {
        return Entities.ALL;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        DbName active = router.getActive();
        List<Map<String, Object>> databases = new ArrayList<>();
        for (DbName name : DbName.values()) {
            Map<String, Integer> counts = new LinkedHashMap<>();
            int total = 0;
            for (EntityDef def : Entities.ALL) {
                int n = router.store(name).count(def);
                counts.put(def.name(), n);
                total += n;
            }
            Map<String, Object> db = new LinkedHashMap<>();
            db.put("name", name.name());
            db.put("label", name.label());
            db.put("engine", name.engine());
            db.put("role", name == active ? "LIVE" : "INACTIVE");
            db.put("totalRows", total);
            db.put("pendingChanges", router.store(name).countChanges());
            db.put("counts", counts);
            databases.add(db);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("active", active.name());
        result.put("activeLabel", active.label());
        result.put("switching", gate.isSwitching());
        result.put("databases", databases);
        return result;
    }

    // ---- generic CRUD: db parameter picks A or B for reading, writes always go to the live database ----
    @GetMapping("/data/{entity}")
    public List<Map<String, Object>> list(@PathVariable String entity, @RequestParam(required = false) String db) {
        DbName name = db == null || db.isBlank() ? router.getActive() : DbName.parse(db);
        return entityService.list(name, entity);
    }

    @GetMapping("/data/{entity}/{id}")
    public Map<String, Object> get(@PathVariable String entity, @PathVariable long id,
                                   @RequestParam(required = false) String db) {
        DbName name = db == null || db.isBlank() ? router.getActive() : DbName.parse(db);
        return entityService.get(name, entity, id);
    }

    @PostMapping("/data/{entity}")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> create(@PathVariable String entity, @RequestBody Map<String, Object> body) {
        return entityService.create(entity, body);
    }

    @PutMapping("/data/{entity}/{id}")
    public Map<String, Object> update(@PathVariable String entity, @PathVariable long id,
                                      @RequestBody Map<String, Object> body) {
        return entityService.update(entity, id, body);
    }

    @DeleteMapping("/data/{entity}/{id}")
    public Map<String, Object> delete(@PathVariable String entity, @PathVariable long id) {
        entityService.delete(entity, id);
        return Map.of("deleted", id);
    }

    // ---- business operation ----
    @GetMapping("/orders")
    public List<Map<String, Object>> listOrders(@RequestParam(required = false) String db) {
        DbName name = db == null || db.isBlank() ? router.getActive() : DbName.parse(db);
        return entityService.list(name, "orders");
    }

    @GetMapping("/orders/{id}")
    public Map<String, Object> getOrder(@PathVariable long id, @RequestParam(required = false) String db) {
        DbName name = db == null || db.isBlank() ? router.getActive() : DbName.parse(db);
        return entityService.get(name, "orders", id);
    }

    @PostMapping("/orders/place")
    @ResponseStatus(HttpStatus.CREATED)
    public Map<String, Object> placeOrder(@RequestBody Map<String, Object> body) {
        return orderService.place(body);
    }

    // ---- switching ----
    /** Copies only the changed rows. ?full=true copies every table (repair mode). */
    @PostMapping("/switch")
    public SwitchResult switchDatabase(@RequestParam(defaultValue = "false") boolean full) {
        return switchService.switchToOther(full);
    }

    @GetMapping("/switch/history")
    public List<SwitchResult> history() {
        return switchService.history();
    }
}
