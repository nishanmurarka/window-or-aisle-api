package com.windoworaisle.api.chat;

import com.windoworaisle.api.DatabaseTest;
import javax.sql.DataSource;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import static org.assertj.core.api.Assertions.assertThat;

class ChatMigrationTest extends DatabaseTest {
    @Autowired
    DataSource dataSource;

    @Test
    void blankAndV11SchemasMigrateToChat() {
        for (boolean upgrade : new boolean[] { false, true }) {
            String schema = "chat_test_" + UUID.randomUUID().toString().replace("-", "");
            db.execute("CREATE SCHEMA " + schema);
            try {
                if (upgrade)
                    Flyway.configure().dataSource(dataSource).schemas(schema).target("11").load().migrate();
                var flyway = Flyway.configure().dataSource(dataSource).schemas(schema).load();
                var result = flyway.migrate();
                assertThat(result.success).isTrue();
                assertThat(result.migrationsExecuted).isEqualTo(upgrade ? 1 : 12);
                flyway.validate();
            } finally {
                db.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
