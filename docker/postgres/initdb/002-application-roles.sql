-- The application's database roles (issue #359, V42). Runs once, on a fresh volume, as POSTGRES_USER
-- (`finaxis`), which owns the schema and runs Flyway. The application connects as
-- `finaxis_app_login`, a member of the NOLOGIN group role `finaxis_app` that V42 grants; V42
-- creates the group role itself when it is absent, but not the login role, which is an operator's.
-- LOCAL DEVELOPMENT ONLY: the password is the application.yaml default.
CREATE ROLE finaxis_app NOLOGIN;
CREATE ROLE finaxis_app_login LOGIN PASSWORD 'finaxis_app_login' IN ROLE finaxis_app;
