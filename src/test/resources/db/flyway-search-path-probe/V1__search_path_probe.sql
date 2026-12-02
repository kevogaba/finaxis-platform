-- Test-only migration for DatabaseApplicationRoleCheckIntegrationTests: one table, created
-- unqualified, so the schema it lands in is the schema Flyway's connection resolves.
CREATE TABLE search_path_probe (id INTEGER PRIMARY KEY);
