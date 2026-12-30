package com.memento3d.shared.config;

import com.memento3d.inventory.infrastructure.persistence.repository.InventoryBalanceRepository;
import com.memento3d.printers.infrastructure.persistence.repository.PrinterRepository;
import com.memento3d.warehouse.domain.model.Warehouse;
import com.memento3d.warehouse.domain.model.WarehouseStatus;
import com.memento3d.warehouse.infrastructure.persistence.repository.WarehouseMembershipRepository;
import com.memento3d.warehouse.infrastructure.persistence.repository.WarehouseRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Starts on an empty database that already holds the warehouse migration V9 creates, as every new database does. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:seeder_test_db;DB_CLOSE_DELAY=-1;MODE=PostgreSQL",
        "app.seed.demo-data.enabled=true"})
@ActiveProfiles("test")
class InventoryDataSeederTest {

    @TestConfiguration
    static class WarehouseFromMigration {
        @Bean
        @Order(Ordered.HIGHEST_PRECEDENCE)
        CommandLineRunner createV9Warehouse(WarehouseRepository warehouses) {
            return args -> warehouses.save(Warehouse.builder()
                    .code("WH-HCM-01").name("Ho Chi Minh Central 3D Hub").status(WarehouseStatus.ACTIVE).build());
        }
    }

    @Autowired private InventoryDataSeeder seeder;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private WarehouseRepository warehouses;
    @Autowired private WarehouseMembershipRepository members;
    @Autowired private InventoryBalanceRepository balances;
    @Autowired private PrinterRepository printers;

    private Map<String, Long> rowsPerTable() {
        Map<String, Long> rows = new TreeMap<>();
        for (String table : jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'PUBLIC'", String.class)) {
            rows.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM \"" + table + "\"", Long.class));
        }
        return rows;
    }

    @Test
    @DisplayName("a new database gets all demo data although WH-HCM-01 exists, and a second start adds nothing")
    void seedsCompletelyAndOnlyOnce() {
        Map<String, Long> afterFirstStart = rowsPerTable();
        assertEquals(3, warehouses.count());
        assertEquals(4, members.count());
        assertEquals(3, balances.count());
        assertEquals(6, printers.count());
        // Products (and so orders) come from migration V12, which does not run on this test database.
        for (String table : new String[]{"users", "materials", "print_jobs", "scans"}) {
            assertTrue(afterFirstStart.entrySet().stream()
                    .anyMatch(e -> e.getKey().equalsIgnoreCase(table) && e.getValue() > 0), table + " is empty");
        }

        seeder.run();

        assertEquals(afterFirstStart, rowsPerTable());
    }
}
