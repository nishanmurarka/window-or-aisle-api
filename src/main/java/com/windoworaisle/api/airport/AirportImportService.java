package com.windoworaisle.api.airport;

import com.windoworaisle.api.airport.AirportCsvParser.AirportRecord;
import com.windoworaisle.api.airport.AirportCsvParser.ParseResult;
import java.io.IOException;
import java.io.InputStream;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class AirportImportService {
    private static final Logger log = LoggerFactory.getLogger(AirportImportService.class);
    private static final int BATCH_SIZE = 500;

    private static final String DELETE_CONFLICTING_IATA_SQL =
            "DELETE FROM airports WHERE iata_code = ? AND id <> ?";

    private static final String UPSERT_SQL = """
            INSERT INTO airports (id, iata_code, icao_code, name, city, country_code, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, now())
            ON CONFLICT (id) DO UPDATE SET
                iata_code = EXCLUDED.iata_code,
                icao_code = EXCLUDED.icao_code,
                name = EXCLUDED.name,
                city = EXCLUDED.city,
                country_code = EXCLUDED.country_code,
                updated_at = now()
            WHERE (airports.iata_code, airports.icao_code, airports.name, airports.city, airports.country_code)
                  IS DISTINCT FROM (EXCLUDED.iata_code, EXCLUDED.icao_code, EXCLUDED.name, EXCLUDED.city, EXCLUDED.country_code)
            """;

    public record ImportSummary(int parsed, int changedRows, int skippedInvalid, int skippedDuplicates) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final AirportService airportService;

    public AirportImportService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager,
            AirportService airportService) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.airportService = airportService;
    }

    public ImportSummary importCsv(InputStream input) throws IOException {
        ParseResult parsed = AirportCsvParser.parse(input);
        List<AirportRecord> airports = parsed.airports();
        if (airports.isEmpty()) {
            throw new IllegalArgumentException("Airport dataset contains no valid airports.");
        }

        Integer changed = transactions.execute(status -> persistBatch(airports));
        int changedRows = changed == null ? 0 : changed;

        // Invalidate only after the transaction has committed successfully.
        if (changedRows > 0) {
            airportService.invalidate();
        }

        log.info("Imported airports dataset: valid={}, changed={}, skippedInvalid={}, skippedDuplicates={}",
                airports.size(), changedRows, parsed.skippedInvalid(), parsed.skippedDuplicates());
        return new ImportSummary(airports.size(), changedRows, parsed.skippedInvalid(), parsed.skippedDuplicates());
    }

    private int persistBatch(List<AirportRecord> airports) {
        int changed = 0;
        for (int start = 0; start < airports.size(); start += BATCH_SIZE) {
            List<AirportRecord> chunk = airports.subList(start, Math.min(start + BATCH_SIZE, airports.size()));
            changed += sumPositive(jdbc.batchUpdate(DELETE_CONFLICTING_IATA_SQL, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    AirportRecord row = chunk.get(i);
                    ps.setString(1, row.iataCode());
                    ps.setLong(2, row.id());
                }

                @Override
                public int getBatchSize() {
                    return chunk.size();
                }
            }));
            changed += sumPositive(jdbc.batchUpdate(UPSERT_SQL, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    AirportRecord row = chunk.get(i);
                    ps.setLong(1, row.id());
                    ps.setString(2, row.iataCode());
                    if (row.icaoCode() == null) {
                        ps.setNull(3, Types.VARCHAR);
                    } else {
                        ps.setString(3, row.icaoCode());
                    }
                    ps.setString(4, row.name());
                    if (row.city() == null) {
                        ps.setNull(5, Types.VARCHAR);
                    } else {
                        ps.setString(5, row.city());
                    }
                    ps.setString(6, row.countryCode());
                }

                @Override
                public int getBatchSize() {
                    return chunk.size();
                }
            }));
        }
        return changed;
    }

    private static int sumPositive(int[] counts) {
        int sum = 0;
        for (int count : counts) {
            if (count > 0) {
                sum += count;
            }
        }
        return sum;
    }
}
