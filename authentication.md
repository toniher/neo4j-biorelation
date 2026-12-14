# Authentication and Network Hardening Plan

## Goal Description

Harden Neo4j 5.26.34 Community Edition deployments of the `/biodb` unmanaged extension across Docker, Docker Compose, Singularity/Apptainer, and the `populate.py` online stages so that instances are locked down by default and safe to expose behind a reverse proxy on shared networks.

Because Neo4j **Community Edition** does not include RBAC (`reader` role is Enterprise-only), any authenticated Bolt or HTTP Cypher user has write privileges unless database-level read-only mode (`server.databases.read_only`) is enabled and HTTP Cypher modules are disabled. This plan combines five layers of defense:

1. **Authentication enabled by default**: Remove `ENV NEO4J_AUTH=none` from [Dockerfile](Dockerfile), require explicit `NEO4J_AUTH` in [docker-compose.yml](docker-compose.yml) (via `.env` or environment, no hardcoded default password), and set `dbms.security.auth_enabled=true` in [singularity/neo4j.conf](singularity/neo4j.conf).
2. **Loopback network binding by default**: Bind host ports `7474` and `7687` to `127.0.0.1` in [docker-compose.yml](docker-compose.yml) and `server.default_listen_address=127.0.0.1` in [singularity/neo4j.conf](singularity/neo4j.conf).
3. **Minimal HTTP attack surface**: Set `server.http_enabled_modules=UNMANAGED_EXTENSIONS` by default so `/db/*/tx/*`, `/db/*/query/v2`, and `/browser/*` are not mounted on port `7474`, and set `dbms.security.http_auth_allowlist=/,/browser.*,/biodb/helloworld` so liveness checks work without exposing graph data.
4. **Kernel-level read-only mode**: Expose `NEO4J_READ_ONLY_DATABASES` (`server.databases.read_only=biorelation`) to lock `biorelation` read-only at the storage kernel after `indexes.cypher` is applied (protecting Bolt clients such as `neo4j/mcp` as well).
5. **Reverse-proxy isolation (`proxy` profile)**: Add an optional `nginx:1.27-alpine` Compose service (`--profile proxy`) that forwards only rate-limited `GET`/`HEAD /biodb/*` requests over the internal Compose network while Neo4j's Bolt and HTTP ports stay bound strictly to `127.0.0.1`.

```mermaid
flowchart LR
    Client["External Client"] -->|"GET / HEAD /biodb/* (rate-limited)"| Proxy["Nginx Proxy (optional --profile proxy)"]
    Local["Localhost / Tunnel / MCP"] -->|"127.0.0.1:7474 or 127.0.0.1:7687 (Auth required)"| Neo4j
    Proxy -->|"Internal Docker net :7474"| Neo4j["Neo4j 5.26.34 Community"]
    subgraph Neo4jHardening["Neo4j Runtime Controls"]
        Auth["dbms.security.auth_enabled=true\nAllowlist: /, /biodb/helloworld"]
        Modules["server.http_enabled_modules=\nUNMANAGED_EXTENSIONS"]
        RO["server.databases.read_only=\nbiorelation (post-index)"]
    end
    Neo4j --- Neo4jHardening
```

## User Review Required

> [!WARNING]
> **Breaking change to default local startup**:
> - `docker compose` commands will now require `NEO4J_AUTH` to be defined (for example via `cp .env.example .env` and setting `NEO4J_AUTH=neo4j/<min-8-char-password>`, or explicitly passing `NEO4J_AUTH=none` for unauthenticated local-only testing).
> - Port `7474` will only mount `/biodb/*` (`UNMANAGED_EXTENSIONS`) by default; Neo4j Browser and HTTP Cypher endpoints are disabled unless `NEO4J_HTTP_ENABLED_MODULES=UNMANAGED_EXTENSIONS,BROWSER,TRANSACTIONAL_ENDPOINTS,QUERY_API_ENDPOINTS` is set.
> - Host ports `7474` and `7687` bind to `127.0.0.1` instead of `0.0.0.0` unless `NEO4J_BIND_ADDRESS` is overridden.

> [!IMPORTANT]
> **Two-step read-only database lock**:
> `server.databases.read_only=biorelation` (`NEO4J_READ_ONLY_DATABASES=biorelation`) blocks schema DDL as well as data writes. Apply schema indexes (`populate.py index` / `indexes.cypher`) on first boot while `NEO4J_READ_ONLY_DATABASES` is empty, then set `NEO4J_READ_ONLY_DATABASES=biorelation` and restart `neo4j` for production/shared-network operation.

## Proposed Changes

### Container, Environment & Reverse Proxy Configuration

#### [MODIFY] [Dockerfile](Dockerfile)
Remove `NEO4J_AUTH=none` so standalone `docker run` invocations inherit Neo4j's upstream authenticated default, and bake in hardened HTTP module and healthcheck allowlist defaults (still overridable via `-e`):

```dockerfile
ENV NEO4J_initial_dbms_default__database=biorelation \
    NEO4J_server_unmanaged__extension__classes=cat.cau.neo4j.biorelation.rest=/biodb \
    NEO4J_server_http__enabled__modules=UNMANAGED_EXTENSIONS \
    NEO4J_dbms_security_http__auth__allowlist=/,/browser.*,/biodb/helloworld
```

#### [MODIFY] [docker-compose.yml](docker-compose.yml)
- Bind `neo4j` ports to `${NEO4J_BIND_ADDRESS:-127.0.0.1}` (`${NEO4J_HTTP_PORT:-7474}:7474` and `${NEO4J_BOLT_PORT:-7687}:7687`).
- Require `NEO4J_AUTH` via `${NEO4J_AUTH:?Set NEO4J_AUTH=neo4j/<password> (min 8 chars) in .env or environment, or NEO4J_AUTH=none for local dev}` (no hardcoded weak password).
- Expose `NEO4J_server_http__enabled__modules` (`${NEO4J_HTTP_ENABLED_MODULES:-UNMANAGED_EXTENSIONS}`), `NEO4J_dbms_security_http__auth__allowlist` (`${NEO4J_HTTP_AUTH_ALLOWLIST:-/,/browser.*,/biodb/helloworld}`), `NEO4J_dbms_security_http__access__control__allow__origin` (`${NEO4J_CORS_ALLOW_ORIGIN:-*}`), and `NEO4J_server_databases_read__only` (`${NEO4J_READ_ONLY_DATABASES:-}`).
- Add optional `proxy` service (`profiles: ["proxy"]`, `image: nginx:1.27-alpine`, `read_only: true`, `tmpfs` for `/var/cache/nginx`, `/var/run`, `/tmp`) listening on `${PROXY_BIND_ADDRESS:-127.0.0.1}:${PROXY_PORT:-8080}:8080` and forwarding only `GET`/`HEAD` requests under `/biodb/` to `http://neo4j:7474`.

#### [NEW] [deploy/nginx/biodb.conf.template](deploy/nginx/biodb.conf.template)
Nginx configuration template (processed with `NGINX_ENVSUBST_FILTER=^PROXY_`):
- `server_tokens off;`
- `limit_req_zone $binary_remote_addr zone=biodb_rate:10m rate=${PROXY_RATE_LIMIT};` (default `30r/s`, burst `60`)
- `location = /biodb/helloworld` and `location /biodb/`: allow only `GET` and `HEAD` (`limit_except GET HEAD { deny all; }`), forward `Authorization` header to `http://neo4j:7474`, enforce `proxy_read_timeout ${PROXY_READ_TIMEOUT};` (default `30s`), and add `X-Content-Type-Options: nosniff` and `X-Frame-Options: DENY`.
- `location /`: `return 404;` so `/db/*`, `/dbms/*`, and `/browser/*` are unreachable through the proxy regardless of Neo4j module settings.

#### [NEW] [.env.example](.env.example)
Template documenting `NEO4J_AUTH`, `NEO4J_DATABASE`, `NEO4J_BIND_ADDRESS`, `NEO4J_HTTP_ENABLED_MODULES`, `NEO4J_HTTP_AUTH_ALLOWLIST`, `NEO4J_READ_ONLY_DATABASES`, `NEO4J_CORS_ALLOW_ORIGIN`, memory settings, and `PROXY_*` settings.

#### [MODIFY] [.gitignore](.gitignore)
Ignore `.env` and `.env.*` (with `!.env.example`) so local credentials are never committed.

---

### Singularity / Apptainer Hardening

#### [MODIFY] [singularity/neo4j.conf](singularity/neo4j.conf)
- Set `dbms.security.auth_enabled=true`.
- Change `server.default_listen_address=0.0.0.0` to `server.default_listen_address=127.0.0.1`.
- Add `server.http_enabled_modules=UNMANAGED_EXTENSIONS` (with commented full-module alternative for Neo4j Browser) and `dbms.security.http_auth_allowlist=/,/browser.*,/biodb/helloworld`.
- Add commented `#server.databases.read_only=biorelation` (to uncomment after running `indexes.cypher`) and `#dbms.security.http_access_control_allow_origin=*`.

---

### Data Population CLI Credential Support

#### [MODIFY] [populate/populate.py](populate/populate.py)
- Add `--username` (default `os.environ.get("NEO4J_USERNAME", "")`) and `--password` (default `os.environ.get("NEO4J_PASSWORD", "")`) options to `build_parser()`.
- Add `resolve_bolt_auth(args, environ)` with precedence:
  1. Explicit `--username` / `--password` (or `NEO4J_USERNAME` / `NEO4J_PASSWORD`).
  2. `NEO4J_AUTH` environment variable: ignore when unset or `none` (case-insensitive); split on the first `/` (`user, sep, password = raw.partition("/")`) so passwords containing `/` are preserved; raise `ValueError` if non-empty, not `none`, and missing `/`.
- Update `stage_index` and `stage_xref_online` to pass `NEO4J_USERNAME` and `NEO4J_PASSWORD` via a copied subprocess `env` dictionary (`subprocess.run(cmd, env=sub_env, ...)`) so credentials never appear in `ps` argument lists or log output, and so `docker compose exec neo4j python3 /opt/biorelation/populate/populate.py index` authenticates automatically using the container's `NEO4J_AUTH`.

---

### Automated Tests

#### [MODIFY] [src/test/java/cat/cau/neo4j/biorelation/rest/BioRelationExtensionTest.java](src/test/java/cat/cau/neo4j/biorelation/rest/BioRelationExtensionTest.java)
Add two in-process Neo4j 5.26.34 security/hardening integration tests:
1. `authenticatedAndModuleRestrictedServerProtectsBiodbAndDisablesHttpCypher`:
   - Starts an embedded server with `GraphDatabaseSettings.auth_enabled = true`, `ServerSettings.http_enabled_modules = EnumSet.of(ConfigurableServerModules.UNMANAGED_EXTENSIONS)`, and `ServerSettings.http_auth_allowlist = List.of("/", "/browser.*", "/biodb/helloworld")`.
   - Sets a user password (`neo4j` / `biorelation-test-pass`) in `system`.
   - Verifies unauthenticated `GET /biodb/helloworld` returns `200`, unauthenticated and wrong-password `GET /biodb/distance/tax/9606/10114` return `401`, Basic-authenticated `GET /biodb/distance/tax/9606/10114` returns `200`, and authenticated `POST /db/biorelation/tx/commit`, `POST /db/biorelation/query/v2`, and `GET /browser/` all return `404`.
2. `readOnlyDatabaseAllowsBiodbQueriesAndRejectsWrites`:
   - Dynamically marks `biorelation` read-only via `((Config) server.config()).setDynamic(GraphDatabaseSettings.read_only_databases, Set.of(BioRelation.DEFAULT_DATABASE_NAME), "test")` after loading `FIXTURE`.
   - Verifies `/biodb/distance/...`, `/biodb/common/...`, `/biodb/leafnodes/...`, and `/biodb/rels/...` succeed with `200`, while a kernel write transaction on `biorelation` fails with `WriteOperationsNotAllowedException`.

#### [MODIFY] [populate/test_populate.py](populate/test_populate.py)
Add unit tests covering `resolve_bolt_auth` and `stage_index` / `stage_xref_online` subprocess environment passing:
- `NEO4J_AUTH=none` / unset -> no auth vars injected.
- `NEO4J_AUTH=neo4j/s3cr3t/with/slashes` -> `("neo4j", "s3cr3t/with/slashes")`.
- `--username` / `--password` and `NEO4J_USERNAME` / `NEO4J_PASSWORD` override `NEO4J_AUTH`.
- Malformed `NEO4J_AUTH` (no `/` and not `none`) raises `ValueError`.
- `stage_index` invokes `subprocess.run` with `NEO4J_USERNAME` and `NEO4J_PASSWORD` in `env` and never in `cmd`.

---

### Documentation & Project Checklist

#### [MODIFY] [README.md](README.md)
- Update Docker Compose quickstart to configure `.env` (`cp .env.example .env`), run `docker compose exec neo4j python3 /opt/biorelation/populate/populate.py index`, and authenticate `curl -u neo4j:<password>`.
- Add an **Authentication and network hardening** section covering Neo4j Community Edition security model (no RBAC `reader` role -> use `server.databases.read_only=biorelation` + `server.http_enabled_modules=UNMANAGED_EXTENSIONS`), loopback binding, the optional `--profile proxy` Nginx reverse proxy, and a TLS-terminating Caddyfile example for shared networks.

#### [MODIFY] [populate/README.md](populate/README.md)
- Document `--username` / `--password` (`NEO4J_USERNAME` / `NEO4J_PASSWORD` / `NEO4J_AUTH`) for `index` and `xref-online`, and update the quickstart index step to `docker compose exec neo4j python3 /opt/biorelation/populate/populate.py index`.

#### [MODIFY] [singularity/README.md](singularity/README.md)
- Add offline `neo4j-admin dbms set-initial-password` setup before first instance start, authenticated `populate.py index` execution, enabling `server.databases.read_only=biorelation` afterwards, and loopback vs reverse-proxy exposure guidance.

#### [MODIFY] [CLAUDE.md](CLAUDE.md)
- Update deployment and configuration notes to reflect authenticated defaults, `127.0.0.1` binding, `UNMANAGED_EXTENSIONS` HTTP module lockdown, post-index `server.databases.read_only`, and the `proxy` Compose profile.

#### [MODIFY] [todo.md](todo.md)
- Mark **Authentication and network hardening** (`[x]`) complete with a concise summary of implemented controls.
- Update the **Docker Compose smoke test** commands at the top of `todo.md` to pass `NEO4J_AUTH`, use `populate.py index`, and pass `-u` to `curl` on authenticated routes.

## Verification Plan

### Automated Tests
```bash
mvn -B clean test package
python3 -m unittest discover -s populate -p 'test_*.py' -v
```
If `docker compose` is available on the host, validate Compose interpolation and profile rendering (non-destructive):
```bash
NEO4J_AUTH=neo4j/testpassword123 docker compose --profile populate --profile proxy config --quiet
```

### Manual Verification
1. Copy `.env.example` to `.env` and set `NEO4J_AUTH=neo4j/<strong-password>`.
2. Build and populate the `human` smoke-test profile, start `neo4j`, apply indexes via `docker compose exec neo4j python3 /opt/biorelation/populate/populate.py index`, then set `NEO4J_READ_ONLY_DATABASES=biorelation` and run `docker compose --profile proxy up -d`.
3. Confirm:
   - `ss -tlnp` shows ports `7474`, `7687`, and `8080` bound only to `127.0.0.1` (unless `PROXY_BIND_ADDRESS` was set for LAN exposure).
   - `curl -i http://127.0.0.1:8080/biodb/helloworld` returns `200 Hello World!`.
   - `curl -i http://127.0.0.1:8080/biodb/distance/tax/9606/10114` returns `401`, and `curl -fsS -u neo4j:<strong-password> http://127.0.0.1:8080/biodb/distance/tax/9606/10114` returns `200`.
   - `curl -i -X POST http://127.0.0.1:8080/biodb/helloworld` returns `405`/`403`, and `curl -i http://127.0.0.1:8080/db/biorelation/tx/commit` returns `404`.
