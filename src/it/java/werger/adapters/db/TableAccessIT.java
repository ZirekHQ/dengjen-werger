package werger.adapters.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

class TableAccessIT {
    private static final Path MIGRATION = Path.of("db/migrations/V13__row_level_security.sql");

    // A plain view or a materialized view reads with its owner's rights, which skip row level security.
    private static final String UNPROTECTED = """
            select relname from pg_class
            where relnamespace = 'public'::regnamespace
              and ((relkind in ('r', 'p') and not relrowsecurity)
                or relkind = 'm'
                or (relkind = 'v'
                  and not coalesce(reloptions && '{security_invoker=true,security_invoker=on}', false)))
            order by relname
            """;

    private static final String TABLES = """
            select relname from pg_class
            where relnamespace = 'public'::regnamespace and relkind in ('r', 'p')
            order by relname
            """;

    private static final String ROWS_IN_EVERY_TABLE = """
            insert into languages (code, name) values ('x-access', 'access');
            insert into users (id) values
              ('00000000-0000-0000-0000-000000000001'), ('00000000-0000-0000-0000-000000000002');
            insert into work_items (id, source_adapter, external_id, language_code, source_text)
              values ('00000000-0000-0000-0000-000000000003', 'access', '1', 'x-access', 'OK');
            insert into submissions (id, work_item_id, submitter_id, proposed_translation)
              values ('00000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-000000000003',
                '00000000-0000-0000-0000-000000000001', 'x');
            insert into reviews (submission_id, reviewer_id, verdict)
              values ('00000000-0000-0000-0000-000000000004', '00000000-0000-0000-0000-000000000002', 'approved');
            insert into points_ledger (user_id, submission_id, reason, amount)
              values ('00000000-0000-0000-0000-000000000001', '00000000-0000-0000-0000-000000000004',
                'submission_approved', 1);
            insert into streak_state (user_id) values ('00000000-0000-0000-0000-000000000001');
            insert into tm_segments (language_code, source_text, target_text, source_adapter)
              values ('x-access', 'OK', 'x', 'access');
            insert into pronunciation_fixes (id, language_code, written, say_kind, say, submitter_id)
              values ('00000000-0000-0000-0000-000000000005', 'x-access', 'a', 'respelling', 'b',
                '00000000-0000-0000-0000-000000000001');
            insert into pronunciation_fix_reviews (fix_id, reviewer_id, verdict)
              values ('00000000-0000-0000-0000-000000000005', '00000000-0000-0000-0000-000000000002', 'approved');
            insert into pack_entries (id, language_code, kind, key, sound_class, example_word, submitter_id)
              values ('00000000-0000-0000-0000-000000000006', 'x-access', 'sound', 'a', 'vowel', 'av',
                '00000000-0000-0000-0000-000000000001');
            insert into pack_entry_reviews (entry_id, reviewer_id, verdict)
              values ('00000000-0000-0000-0000-000000000006', '00000000-0000-0000-0000-000000000002', 'approved');
            insert into language_speakers (language_code, user_id)
              values ('x-access', '00000000-0000-0000-0000-000000000001');
            insert into language_invites (token, language_code, inviter_id, expires_at)
              values ('access', 'x-access', '00000000-0000-0000-0000-000000000001', now());
            insert into volunteer_terms (user_id, sources, credit_kind)
              values ('00000000-0000-0000-0000-000000000001', 'x', 'none');
            insert into account_deletions (subject_hash, deleted_at) values (sha256('access'), now());
            """;

    // The roles Supabase's Data API signs in as; a plain Postgres has neither.
    private static final String SUPABASE_ROLES_WITH_DEFAULT_GRANTS = """
            do $$
            declare api_role text;
            begin
              foreach api_role in array array['anon', 'authenticated'] loop
                if not exists (select from pg_roles where rolname = api_role) then
                  execute format('create role %I nologin', api_role);
                  execute format('grant %I to current_user', api_role);
                end if;
              end loop;
            end $$;
            grant usage on schema public to anon, authenticated;
            grant all on all tables in schema public to anon, authenticated;
            grant all on all functions in schema public to anon, authenticated;
            alter default privileges in schema public grant all on tables to anon, authenticated;
            alter default privileges in schema public grant all on sequences to anon, authenticated;
            alter default privileges in schema public grant all on functions to anon, authenticated;
            """;

    @FunctionalInterface
    private interface Scenario {
        void run(Connection connection, JdbcTemplate jdbc) throws SQLException, IOException;
    }

    private static void rolledBack(Scenario scenario) throws SQLException, IOException {
        try (ItFixture fixture = ItFixture.open("access");
                Connection connection = fixture.pool().getConnection()) {
            connection.setAutoCommit(false);
            try {
                scenario.run(connection, new JdbcTemplate(new SingleConnectionDataSource(connection, true)));
            } finally {
                connection.rollback();
            }
        }
    }

    private static void assertRefused(Connection connection, JdbcTemplate jdbc, String sql, String reason)
            throws SQLException {
        Savepoint before = connection.setSavepoint();
        assertThatThrownBy(() -> jdbc.execute(sql)).as(sql).rootCause().hasMessageContaining(reason);
        connection.rollback(before);
    }

    @Test
    void everyTableAndViewIsProtected() throws Exception {
        rolledBack((connection, jdbc) -> assertThat(jdbc.queryForList(UNPROTECTED, String.class))
                .as("tables without row level security, and views that bypass it")
                .isEmpty());
    }

    @Test
    void theProtectionCheckNamesAnUnprotectedTableAndView() throws Exception {
        rolledBack((connection, jdbc) -> {
            jdbc.execute("create table forgotten_table (id int)");
            jdbc.execute("create view forgotten_view as select 1 as id");
            assertThat(jdbc.queryForList(UNPROTECTED, String.class)).contains("forgotten_table", "forgotten_view");
        });
    }

    @Test
    void theConnectedRoleIsNotSubjectToRowLevelSecurity() throws Exception {
        String hidden = """
                select c.relname from pg_class c, pg_roles me
                where me.rolname = current_user and c.relnamespace = 'public'::regnamespace and c.relkind in ('r', 'p')
                  and not me.rolsuper and not me.rolbypassrls
                  and (c.relforcerowsecurity or not pg_has_role(c.relowner, 'USAGE'))
                """;
        rolledBack((connection, jdbc) ->
                assertThat(jdbc.queryForList(hidden, String.class)).isEmpty());
    }

    @Test
    void aRoleGivenEveryGrantReadsAndWritesNothing() throws Exception {
        rolledBack((connection, jdbc) -> {
            jdbc.execute(ROWS_IN_EVERY_TABLE);
            List<String> tables = jdbc.queryForList(TABLES, String.class);
            tables.forEach(table -> assertThat(countRows(jdbc, table))
                    .as("rows seeded in " + table)
                    .isPositive());
            for (String role : List.of("werger_it_anon", "werger_it_authenticated")) {
                becomeGrantedRole(jdbc, role);
                for (String table : tables) {
                    assertNoAccess(connection, jdbc, table);
                }
                jdbc.execute("reset role");
            }
        });
    }

    private static int countRows(JdbcTemplate jdbc, String table) {
        return jdbc.queryForObject("select count(*) from " + table, Integer.class);
    }

    private static void becomeGrantedRole(JdbcTemplate jdbc, String role) {
        jdbc.execute("create role " + role + " nologin");
        jdbc.execute("grant " + role + " to current_user");
        jdbc.execute("grant usage on schema public to " + role);
        jdbc.execute("grant all on all tables in schema public to " + role);
        jdbc.execute("set local role " + role);
    }

    private static void assertNoAccess(Connection connection, JdbcTemplate jdbc, String table) throws SQLException {
        String column = jdbc.queryForObject(
                "select quote_ident(attname) from pg_attribute where attrelid = ?::regclass and attnum = 1",
                String.class,
                table);
        assertThat(countRows(jdbc, table)).as("rows read from " + table).isZero();
        assertThat(jdbc.update("update " + table + " set " + column + " = " + column))
                .as("rows updated in " + table)
                .isZero();
        assertThat(jdbc.update("delete from " + table))
                .as("rows deleted from " + table)
                .isZero();
        assertRefused(connection, jdbc, "insert into " + table + " default values", "row-level security");
    }

    @Test
    void theMigrationTakesAwayTheGrantsOfTheDataApiRoles() throws Exception {
        rolledBack((connection, jdbc) -> {
            jdbc.execute(SUPABASE_ROLES_WITH_DEFAULT_GRANTS);
            jdbc.execute(Files.readString(MIGRATION));
            jdbc.execute("create table later_table (id serial)");
            for (String role : List.of("anon", "authenticated")) {
                assertEverythingDenied(connection, jdbc, role);
            }
        });
    }

    private static void assertEverythingDenied(Connection connection, JdbcTemplate jdbc, String role)
            throws SQLException {
        assertThat(functionsExecutableBy(jdbc, role)).isEmpty();
        jdbc.execute("set local role " + role);
        for (String table : jdbc.queryForList(TABLES, String.class)) {
            assertRefused(connection, jdbc, "select * from " + table, "permission denied");
        }
        assertRefused(connection, jdbc, "select nextval('later_table_id_seq')", "permission denied");
        jdbc.execute("reset role");
    }

    private static List<String> functionsExecutableBy(JdbcTemplate jdbc, String role) {
        String executable = """
                select proname from pg_proc
                where pronamespace = 'public'::regnamespace and proowner = current_user::regrole
                  and has_function_privilege(?, oid, 'execute')
                """;
        return jdbc.queryForList(executable, String.class, role);
    }
}
