/*
 * Copyright 2019-2021, Zhichun Wu
 * Copyright 2024-2026, Arkhn
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.clickhouse.jdbcbridge;

import static com.clickhouse.jdbcbridge.core.DataType.*;

import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

import com.clickhouse.jdbcbridge.core.AdhocPolicy;
import com.clickhouse.jdbcbridge.core.ByteBuffer;
import com.clickhouse.jdbcbridge.core.ColumnDefinition;
import com.clickhouse.jdbcbridge.core.DataType;
import com.clickhouse.jdbcbridge.core.Extension;
import com.clickhouse.jdbcbridge.core.ExtensionManager;
import com.clickhouse.jdbcbridge.core.ConnectionTest;
import com.clickhouse.jdbcbridge.core.LogContext;
import com.clickhouse.jdbcbridge.core.NamedDataSource;
import com.clickhouse.jdbcbridge.impl.JdbcDataSource;
import com.clickhouse.jdbcbridge.core.NamedQuery;
import com.clickhouse.jdbcbridge.core.NamedSchema;
import com.clickhouse.jdbcbridge.core.QueryParameters;
import com.clickhouse.jdbcbridge.core.QueryParser;
import com.clickhouse.jdbcbridge.core.Repository;
import com.clickhouse.jdbcbridge.core.RepositoryManager;
import com.clickhouse.jdbcbridge.core.ResponseWriter;
import com.clickhouse.jdbcbridge.core.TableDefinition;
import com.clickhouse.jdbcbridge.core.UsageStats;
import com.clickhouse.jdbcbridge.core.Utils;
import com.clickhouse.jdbcbridge.impl.ConfigDataSource;
import com.clickhouse.jdbcbridge.impl.JdbcDataSource;
import com.clickhouse.jdbcbridge.impl.JsonFileRepository;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.jvm.ClassLoaderMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmMemoryMetrics;
import io.micrometer.core.instrument.binder.jvm.JvmThreadMetrics;
import io.micrometer.core.instrument.binder.system.ProcessorMetrics;
import io.micrometer.core.instrument.binder.system.UptimeMetrics;
import io.vertx.config.ConfigRetriever;
import io.vertx.config.ConfigRetrieverOptions;
import io.vertx.config.ConfigStoreOptions;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.ext.web.handler.ResponseContentTypeHandler;
import io.vertx.ext.web.handler.TimeoutHandler;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.micrometer.PrometheusScrapingHandler;
import io.vertx.micrometer.VertxPrometheusOptions;

/**
 * Unified data source bridge for ClickHouse.
 *
 * @since 2.0
 */
public class JdbcBridgeVerticle extends AbstractVerticle implements ExtensionManager {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(JdbcBridgeVerticle.class);

    private static volatile long startTime;

    private static final String CONFIG_PATH = Utils.getConfiguration("config", "CONFIG_DIR", "jdbc-bridge.config.dir");
    private static final boolean SERIAL_MODE = Boolean
            .valueOf(Utils.getConfiguration("false", "SERIAL_MODE", "jdbc-bridge.serial.mode"));

    private static final int DEFAULT_SERVER_PORT = 9019;

    private static final String RESPONSE_CONTENT_TYPE = "application/octet-stream";

    private static final String WRITE_RESPONSE = "Ok.";
    // Package-private exposure of the stateless response bodies so unit tests can
    // assert the exact contract without spinning up an HttpServer. These constants
    // are referenced once on the request path inside this class; tests use them
    // read-only.
    static final String PING_RESPONSE = WRITE_RESPONSE + "\n";
    static final String SCHEMA_ALLOWED_RESPONSE = "1\n";
    static final String IDENTIFIER_QUOTE_RESPONSE = NamedDataSource.DEFAULT_QUOTE_IDENTIFIER;
    static final String DEFAULT_ERROR_BODY = "Internal server error";
    static final int DEFAULT_ERROR_STATUS = 500;
    private static final String RESUME_REFUSED_BODY = "The read was cut before the end of the result and cannot be resumed. "
            + "The cause is in the log of the JDBC bridge.";

    private final List<Extension<?>> extensions;

    private final RepositoryManager repos;

    private AdhocPolicy adhocPolicy = AdhocPolicy.fromEnvironment();

    private long scanInterval = 5000L;

    List<Repository<?>> loadRepositories(JsonObject serverConfig) {
        List<Repository<?>> repos = new ArrayList<>();

        Extension<Repository> defaultExt = new Extension<>(JsonFileRepository.class);
        JsonArray declaredRepos = serverConfig == null ? null : serverConfig.getJsonArray("repositories");
        if (declaredRepos == null) {
            // let's go with default extensions
            declaredRepos = new JsonArray();

            declaredRepos.add(NamedDataSource.class.getName());
            declaredRepos.add(NamedSchema.class.getName());
            declaredRepos.add(NamedQuery.class.getName());
        }

        for (Object item : declaredRepos) {
            Repository<?> repo = null;

            if (item instanceof String) {
                repo = defaultExt.newInstance(this, defaultExt.loadClass(String.valueOf(item)));
            } else {
                JsonObject o = (JsonObject) item;

                String entityClassName = o.getString("entity");
                if (entityClassName == null || entityClassName.isEmpty()) {
                    continue;
                }

                String repoClassName = o.getString("repository");

                ArrayList<String> urls = null;
                JsonArray libUrls = o.getJsonArray("libUrls");
                if (repoClassName != null && !repoClassName.isEmpty() && libUrls != null) {
                    urls = new ArrayList<>(libUrls.size());
                    for (Object u : libUrls) {
                        if (u instanceof String) {
                            urls.add((String) u);
                        }
                    }
                }

                Extension<?> ext = Utils.loadExtension(urls, repoClassName);
                if (ext != null) {
                    repo = (Repository<?>) ext.newInstance(this, ext.loadClass(entityClassName));
                }
            }

            if (repo != null) {
                repos.add(repo);
            }
        }

        return repos;
    }

    List<Extension<?>> loadExtensions(JsonObject serverConfig) {
        List<Extension<?>> exts = new ArrayList<>();

        JsonArray declaredExts = serverConfig == null ? null : serverConfig.getJsonArray("extensions");
        if (declaredExts == null) {
            // let's go with default extensions
            declaredExts = new JsonArray();

            declaredExts.add(JdbcDataSource.class.getName());
            declaredExts.add(ConfigDataSource.class.getName());
        }

        for (Object item : declaredExts) {
            Extension<?> ext = null;

            if (item instanceof String) {
                ext = Utils.loadExtension((String) item);
            } else {
                JsonObject o = (JsonObject) item;

                String className = o.getString("class");

                JsonArray libUrls = o.getJsonArray("libUrls");
                if (libUrls != null) {
                    ArrayList<String> urls = new ArrayList<>(libUrls.size());
                    for (Object u : libUrls) {
                        if (u instanceof String) {
                            urls.add((String) u);
                        }
                    }

                    // FIXME duplicated extensions?
                    ext = Utils.loadExtension(urls, className);
                } else {
                    ext = Utils.loadExtension(className);
                }
            }

            if (ext != null) {
                exts.add(ext);
            }
        }

        return exts;
    }

    public JdbcBridgeVerticle() {
        super();

        this.extensions = new ArrayList<>();

        this.repos = Utils.loadService(RepositoryManager.class);
    }

    @Override
    public void start() {
        JsonObject config = Utils.loadJsonFromFile(Paths
                .get(CONFIG_PATH,
                        Utils.getConfiguration("server.json", "SERVER_CONFIG_FILE", "jdbc-bridge.server.config.file"))
                .toString());

        this.scanInterval = config.getLong("configScanPeriod", 5000L);

        this.repos.update(this.loadRepositories(config));
        // extension must be loaded *after* repository is initialized
        this.extensions.addAll(this.loadExtensions(config));

        // initialize extensions so that they're fully ready for use
        for (Extension<?> ext : this.extensions) {
            ext.initialize(this);
        }

        startServer(config,
                Utils.loadJsonFromFile(Paths.get(CONFIG_PATH,
                        Utils.getConfiguration("httpd.json", "HTTPD_CONFIG_FILE", "jdbc-bridge.httpd.config.file"))
                        .toString()));
    }

    private void startServer(JsonObject bridgeServerConfig, JsonObject httpServerConfig) {
        if (httpServerConfig.isEmpty()) {
            // make sure we can pass long queries by default
            httpServerConfig.put("maxInitialLineLength", 2147483647L);
        }

        HttpServer server = vertx.createHttpServer(new HttpServerOptions(httpServerConfig));
        // vertx.createHttpServer(new
        // HttpServerOptions().setTcpNoDelay(false).setTcpKeepAlive(true)
        // .setTcpFastOpen(true).setLogActivity(true));

        long requestTimeout = bridgeServerConfig.getLong("requestTimeout", 5000L);
        long queryTimeout = Math.max(requestTimeout, bridgeServerConfig.getLong("queryTimeout", 60000L));

        log.info("Configured timeouts - Request: {}ms, Query: {}ms", requestTimeout, queryTimeout);

        TimeoutHandler requestTimeoutHandler = TimeoutHandler.create(requestTimeout);
        TimeoutHandler queryTimeoutHandler = TimeoutHandler.create(queryTimeout);

        // https://github.com/vert-x3/vertx-examples/blob/master/web-examples/src/main/java/io/vertx/example/web/mongo/Server.java
        Router router = Router.router(vertx);

        router.route("/metrics").handler(PrometheusScrapingHandler.create());

        router.route().handler(ResponseContentTypeHandler.create()).handler(BodyHandler.create())
                .handler(this::responseHandlers).failureHandler(JdbcBridgeVerticle::errorHandler);

        // stateless endpoints
        router.get("/ping").handler(requestTimeoutHandler).handler(this::handlePing);
        router.get("/schema_allowed").handler(requestTimeoutHandler).handler(this::handleSchemaAllowed);

        router.post("/identifier_quote").produces(RESPONSE_CONTENT_TYPE).handler(requestTimeoutHandler)
                .handler(this::handleIdentifierQuote);
        // columns_info runs blocking JDBC (type inference executes a query), so it
        // must run on a worker thread like / and /write — not on the event loop.
        // On the event loop a slow inference (e.g. Oracle's first hard-parse of a
        // new query) blocks the loop itself, which also prevents queryTimeoutHandler's
        // timer from ever firing, so the response stalls until the client times out.
        router.post("/columns_info").produces(RESPONSE_CONTENT_TYPE).handler(queryTimeoutHandler)
                .blockingHandler(withLogContext(JdbcBridgeVerticle::connectionStringParam, this::handleColumnsInfo),
                        SERIAL_MODE);
        router.post("/").produces(RESPONSE_CONTENT_TYPE).handler(queryTimeoutHandler)
                .handler(JdbcBridgeVerticle::rejectResumedRead)
                .blockingHandler(withLogContext(JdbcBridgeVerticle::connectionStringParam, this::handleQuery),
                        SERIAL_MODE);
        router.post("/write").produces(RESPONSE_CONTENT_TYPE).handler(queryTimeoutHandler)
                .blockingHandler(withLogContext(JdbcBridgeVerticle::connectionStringParam, this::handleWrite),
                        SERIAL_MODE);
        router.post("/test").handler(queryTimeoutHandler)
                .blockingHandler(withLogContext(JdbcBridgeVerticle::connectionStringParam, this::handleTestConnection),
                        SERIAL_MODE);

        log.info("Starting web server...");
        int port = bridgeServerConfig.getInteger("serverPort", DEFAULT_SERVER_PORT);
        server.requestHandler(router).listen(port, action -> {
            if (action.succeeded()) {
                log.info("Server http://0.0.0.0:{} started in {} ms", port, System.currentTimeMillis() - startTime);
            } else {
                log.error("Failed to start server", action.cause());
            }
        });
    }

    private void responseHandlers(RoutingContext ctx) {
        HttpServerRequest req = ctx.request();

        String path = ctx.normalizedPath();
        if (log.isDebugEnabled()) {
            log.debug("[{}] Context:\n{}", path, ctx.data());
            log.debug("[{}] Headers:\n{}", path, req.headers());
            log.debug("[{}] Parameters:\n{}", path, req.params());
        }

        // bad assumption here as it may lead to UTF8 decode issue like #83
        // if (log.isTraceEnabled()) {
        // log.trace("[{}] Body:\n{}", path, ctx.getBodyAsString());
        // }

        // Disable Range requests to prevent HTTP 416 errors on large datasets
        // The bridge streams JDBC results and cannot serve arbitrary byte ranges
        ctx.response().putHeader("Accept-Ranges", "none");

        ctx.response().endHandler(handler -> {
            if (log.isTraceEnabled()) {
                log.trace("[{}] About to end response...", ctx.normalizedPath());
            }
        }).closeHandler(handler -> {
            if (log.isTraceEnabled()) {
                log.trace("[{}] About to close response...", ctx.normalizedPath());
            }
        }).drainHandler(handler -> {
            if (log.isTraceEnabled()) {
                log.trace("[{}] About to drain response...", ctx.normalizedPath());
            }
        }).exceptionHandler(throwable -> {
            log.error("Caught exception", throwable);
        });

        ctx.next();
    }

    /**
     * Refuses to continue a read at a given offset.
     *
     * <p>When a read is cut, ClickHouse sends the query again with the offset it
     * reached ({@code Range: bytes=N-}). A JDBC result cannot be resumed, and
     * ClickHouse refuses a 200 here: running the query again only loads the source,
     * up to {@code http_max_tries} times. ClickHouse does not retry on a 501.
     */
    static void rejectResumedRead(RoutingContext ctx) {
        String range = ctx.request().getHeader("Range");
        if (range == null || range.startsWith("bytes=0-")) {
            ctx.next();
            return;
        }

        log.warn("Refused to resume a read ({}): the previous response was cut", range);
        ctx.response().setStatusCode(501).end(RESUME_REFUSED_BODY);
    }

    static void errorHandler(RoutingContext ctx) {
        Throwable failure = ctx.failure();
        int statusCode = ctx.statusCode();

        if (failure != null) {
            log.error("Failed to respond (status {}): {}", statusCode, failure.getMessage(), failure);
        } else {
            log.error("Failed to respond (status {}) with no exception", statusCode);
        }

        HttpServerResponse response = ctx.response();
        if (response.headWritten()) {
            // The client already received a 200 and part of the rows: only a closed
            // connection tells it that the result is incomplete. Left open, ClickHouse
            // waits until its http_receive_timeout.
            // A null failure is the queryTimeout handler: a stream that is still
            // sending rows must not be cut.
            if (failure != null) {
                response.reset();
            }
            return;
        }

        ErrorResponse resolved = resolveErrorResponse(failure, statusCode);
        response.setStatusCode(resolved.status).end(resolved.body);
    }

    /**
     * Pure-logic core of {@link #errorHandler(RoutingContext)}: maps an
     * optional failure plus the current status code to the response we should
     * send. Extracted as a package-private seam so the contract can be unit
     * tested without standing up an HTTP server.
     *
     * <p>Contract:
     * <ul>
     *   <li>status &lt;= 0 is replaced with {@value #DEFAULT_ERROR_STATUS}</li>
     *   <li>a non-null failure with a non-null message uses that message as the
     *       body; otherwise the body falls back to {@value #DEFAULT_ERROR_BODY}</li>
     * </ul>
     */
    static ErrorResponse resolveErrorResponse(Throwable failure, int statusCode) {
        int status = statusCode > 0 ? statusCode : DEFAULT_ERROR_STATUS;
        String body;
        if (failure != null && failure.getMessage() != null) {
            body = failure.getMessage();
        } else {
            body = DEFAULT_ERROR_BODY;
        }
        return new ErrorResponse(status, body);
    }

    /** Small package-private value object so the seam stays allocation-cheap and trivially testable. */
    static final class ErrorResponse {
        final int status;
        final String body;

        ErrorResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private void handlePing(RoutingContext ctx) {
        ctx.response().end(PING_RESPONSE);
    }

    /**
     * Test a datasource definition without saving it. The request body is a
     * single datasource entity — the exact object stored as a value in
     * config/datasources/datasources.json (the Vault secret) — so the caller
     * sends what it is about to persist. Builds a transient datasource (reusing
     * the same config / inline-CA / driver path as a named one), opens one
     * connection, and returns {@code {ok, code, message}}. Always HTTP 200; the
     * outcome is in the body. The raw driver exception is never returned.
     */
    private void handleTestConnection(RoutingContext ctx) {
        JsonObject config = new JsonObject(ctx.getBodyAsString());
        LogContext.setDataSource(config.getString("id", "connection-test"));
        JsonObject result = testDatasource(getDataSourceRepository(), config);
        ctx.response().putHeader("Content-Type", "application/json").end(result.encode());
    }

    /**
     * Decorates a request handler so every log record emitted while it runs is
     * tagged with the request's datasource (see {@link LogContext} and
     * {@link com.clickhouse.jdbcbridge.core.JsonLogFormatter}). The extractor
     * seeds the context before the delegate runs (typically the raw
     * {@code connection_string} parameter; handlers refine it to the resolved
     * datasource id later), and the context is always cleared afterwards —
     * blocking handlers run on pooled worker threads, so a leftover value
     * would leak into an unrelated request on the same thread. Generic in the
     * input type so the contract is unit-testable without a RoutingContext.
     */
    static <T> Handler<T> withLogContext(Function<T, String> dataSourceExtractor, Handler<T> delegate) {
        return input -> {
            LogContext.setDataSource(dataSourceExtractor.apply(input));
            try {
                delegate.handle(input);
            } finally {
                LogContext.clear();
            }
        };
    }

    private static String connectionStringParam(RoutingContext ctx) {
        return ctx.request().getParam("connection_string");
    }

    /**
     * Build a transient datasource from {@code config} (a single datasource
     * entity), open one connection and return {@code {ok, code, message}}. Pure
     * logic extracted from {@link #handleTestConnection} so it can be tested
     * without deploying an HttpServer. Never throws; a failure is classified.
     */
    static JsonObject testDatasource(Repository<NamedDataSource> repo, JsonObject config) {
        JsonObject result = new JsonObject();
        JdbcDataSource ds = null;
        try {
            JsonObject cfg = config.copy();
            // Test-friendly overrides: a single connection, a bounded wait and
            // fail-fast so an unreachable host doesn't hang the request. None of
            // these change WHETHER the connection succeeds.
            cfg.put("maximumPoolSize", 1);
            if (!cfg.containsKey("connectionTimeout")) {
                cfg.put("connectionTimeout", 8000);
            }
            cfg.put("initializationFailTimeout", 8000);
            ds = (JdbcDataSource) JdbcDataSource.newInstance("connection-test", repo, cfg);
            ds.testConnection();
            result.put("ok", true).put("code", "ok").put("message", "Connection successful.");
        } catch (Throwable t) {
            String code = ConnectionTest.classify(t);
            log.info("Connection test failed: {}", code);
            result.put("ok", false).put("code", code).put("message", ConnectionTest.message(code));
        } finally {
            if (ds != null) {
                try {
                    ds.close();
                } catch (Exception ignore) {
                    // best-effort teardown of the transient test datasource
                }
            }
        }
        return result;
    }

    private void handleSchemaAllowed(RoutingContext ctx) {
        // TODO some datasources do not support schema
        ctx.response().end(SCHEMA_ALLOWED_RESPONSE);
    }

    private NamedDataSource getDataSource(String uri, boolean orCreate) {
        return getDataSource(getDataSourceRepository(), uri, orCreate);
    }

    NamedDataSource getDataSource(Repository<NamedDataSource> repo, String uri, boolean orCreate) {
        // BaseRepository.get throws IllegalArgumentException in multi-type mode when:
        //   - bare-name miss: "NamedDataSource [<id>] does not exist!"
        //   - typed-name with unknown prefix: "Unsupported type of NamedDataSource: <type>"
        //     (createFromType -> getExtensionByType(autoCreate=false) throws)
        // Both are semantically "datasource not found". Convert to null so the
        // caller's null-check + 404 fallback fires consistently rather than
        // bubbling out as a 500 via the verticle's outer catch / errorHandler.
        // This makes /columns_info and /query return 404 (correct semantic)
        // instead of 500 for unknown-datasource requests.
        NamedDataSource ds;
        try {
            ds = repo.get(uri);
        } catch (IllegalArgumentException notFound) {
            if (log.isDebugEnabled()) {
                log.debug("Datasource lookup miss [{}]: {}", uri, notFound.getMessage());
            }
            ds = null;
        }
        if (ds != null) {
            return ds;
        }
        if (!orCreate) {
            return null;
        }
        if (!adhocPolicy.allows(uri)) {
            // Adhoc fall-through is disabled (or the URI doesn't match the
            // configured allowlist). Refuse to construct a NamedDataSource from
            // caller-supplied input; downstream handlers will surface this as a
            // "datasource not found" error.
            log.warn("Refused adhoc datasource [{}]: blocked by adhoc policy", uri);
            return null;
        }
        return new NamedDataSource(uri, null, null);
    }

    // Test seam: replace the boot-loaded policy with a fixture instance.
    void setAdhocPolicy(AdhocPolicy policy) {
        this.adhocPolicy = policy;
    }

    private void handleColumnsInfo(RoutingContext ctx) {
        try {
            final QueryParser parser = QueryParser.fromRequest(ctx, getDataSourceRepository());

            // priority: named/inline schema -> named query -> type inferring
            String rawSchema = parser.getRawSchema();
            LogContext.setSchema(rawSchema);
            String normalizedSchema = parser.getNormalizedSchema();
            NamedSchema namedSchema = getSchemaRepository().get(rawSchema);

            String rawQuery = parser.getRawQuery();
            LogContext.setQuery(parser.getNormalizedQuery());
            log.info("Raw query:\n{}", rawQuery);

            String uri = parser.getConnectionString();
            QueryParameters params = parser.getQueryParameters();
            NamedDataSource ds = getDataSource(uri, params.isDebug());
            String dsId = uri;
            if (ds != null) {
                dsId = ds.getId();
                LogContext.setDataSource(dsId);
                params = ds.newQueryParameters(params);
            }

            NamedQuery namedQuery = getQueryRepository().get(rawQuery);

            TableDefinition tableDef = resolveColumnsTableDef(namedSchema, normalizedSchema, namedQuery, ds,
                    getSchemaRepository(), rawSchema, parser.getNormalizedQuery(), params);

            if (tableDef == null) {
                List<String> availableDs = getDataSourceRepository().getUsageStats().stream()
                    .map(UsageStats::getName)
                    .collect(java.util.stream.Collectors.toList());
                String errorMsg = String.format("Datasource not found: %s. Available datasources: %s",
                    uri, availableDs);
                log.error(errorMsg);
                ctx.fail(404, new IllegalStateException(errorMsg));
                return;
            }

            List<ColumnDefinition> additionalColumns = new ArrayList<ColumnDefinition>();
            if (params.showDatasourceColumn()) {
                additionalColumns.add(new ColumnDefinition(TableDefinition.COLUMN_DATASOURCE, DataType.Str, true,
                        DEFAULT_LENGTH, DEFAULT_PRECISION, DEFAULT_SCALE, null, dsId, null));
            }
            if (params.showCustomColumns() && ds != null) {
                additionalColumns.addAll(ds.getCustomColumns());
            }

            if (additionalColumns.size() > 0) {
                tableDef = new TableDefinition(tableDef, true,
                        additionalColumns.toArray(new ColumnDefinition[additionalColumns.size()]));
            }

            String columnsInfo = tableDef.toString();

            if (log.isDebugEnabled()) {
                log.debug("Columns info:\n[{}]", columnsInfo);
            }
            ctx.response().end(ByteBuffer.asBuffer(columnsInfo));
        } catch (Exception e) {
            log.error("Exception in handleColumnsInfo", e);
            ctx.fail(e);
        }
    }

    /**
     * Pure-logic core of {@link #handleColumnsInfo(RoutingContext)}: resolves
     * which {@link TableDefinition} should describe the response columns,
     * given the already-performed repository lookups and the parser's outputs.
     * Extracted as a package-private seam so the lookup-priority matrix is
     * exhaustively unit-testable without a live Vert.x server / JDBC backend.
     *
     * <p>Priority (matches the historical handler behaviour):
     * <ol>
     *   <li>A non-null {@code namedSchema} wins outright: its columns are
     *       returned.</li>
     *   <li>Otherwise, if {@code normalizedSchema} contains a space, it is
     *       treated as an inline schema spec and parsed via
     *       {@link TableDefinition#fromString(String)}.</li>
     *   <li>Otherwise, if {@code namedQuery} resolved, the query's columns
     *       are returned — except when the query references a {@code schema}
     *       entry in the repository, in which case that schema's columns
     *       win.</li>
     *   <li>Otherwise, if a datasource is available, its
     *       {@link NamedDataSource#getResultColumns(String, String, QueryParameters)}
     *       is consulted (debug / mutation / inferred types).</li>
     *   <li>If every lookup misses and no datasource is available, returns
     *       {@code null} to signal the caller should emit a 404.</li>
     * </ol>
     */
    static TableDefinition resolveColumnsTableDef(NamedSchema namedSchema, String normalizedSchema,
            NamedQuery namedQuery, NamedDataSource ds, Repository<NamedSchema> schemaRepo,
            String rawSchema, String normalizedQuery, QueryParameters params) {
        // Step 1: named schema wins outright.
        if (namedSchema != null) {
            return namedSchema.getColumns();
        }

        // Step 2: inline schema (whitespace-bearing normalized schema string).
        if (normalizedSchema != null && normalizedSchema.indexOf(' ') != -1) {
            return TableDefinition.fromString(normalizedSchema);
        }

        // Step 3: named query, optionally upgrading to a schema it references.
        if (namedQuery != null) {
            NamedSchema referenced = schemaRepo == null ? null : schemaRepo.get(namedQuery.getSchema());
            return referenced != null ? referenced.getColumns() : namedQuery.getColumns();
        }

        // Step 4: fall back to the datasource's column inference.
        if (ds != null) {
            return ds.getResultColumns(rawSchema, normalizedQuery, params);
        }

        // Step 5: nothing left — signal 404 to caller.
        return null;
    }

    private void handleIdentifierQuote(RoutingContext ctx) {
        // don't want to repeat datasource lookup here
        ctx.response().end(ByteBuffer.asBuffer(IDENTIFIER_QUOTE_RESPONSE));
    }

    private void handleQuery(RoutingContext ctx) {
        final Repository<NamedDataSource> manager = getDataSourceRepository();
        final QueryParser parser = QueryParser.fromRequest(ctx, manager);

        final HttpServerResponse resp = ctx.response().setChunked(true);

        if (log.isTraceEnabled()) {
            log.trace("About to execute query...");
        }

        QueryParameters params = parser.getQueryParameters();
        NamedDataSource ds = getDataSource(manager, parser.getConnectionString(), params.isDebug());
        if (ds == null) {
            // Unknown datasource name AND adhoc fall-through denied by AdhocPolicy:
            // surface a 404 rather than NPE-ing inside ds.newQueryParameters(...).
            ctx.response().setStatusCode(404)
                    .end("Datasource [" + parser.getConnectionString() + "] not found");
            return;
        }
        LogContext.setDataSource(ds.getId());
        params = ds.newQueryParameters(params);

        String rawSchema = parser.getRawSchema();
        LogContext.setSchema(rawSchema);
        NamedSchema namedSchema = getSchemaRepository().get(rawSchema);

        String generatedQuery = parser.getRawQuery();
        String normalizedQuery = parser.getNormalizedQuery();
        // try if it's a named query first
        NamedQuery namedQuery = getQueryRepository().get(normalizedQuery);
        // in case the "query" is a local file...
        normalizedQuery = ds.loadSavedQueryAsNeeded(normalizedQuery, params);
        LogContext.setQuery(normalizedQuery);

        if (log.isDebugEnabled()) {
            log.debug("Generated query:\n{}\nNormalized query:\n{}", generatedQuery, normalizedQuery);
        }

        ResponseWriter writer = new ResponseWriter(resp, parser.getStreamOptions(),
                ds.getQueryTimeout(params.getTimeout()));

        long executionStartTime = System.currentTimeMillis();
        if (namedQuery != null) {
            if (log.isDebugEnabled()) {
                log.debug("Found named query: [{}]", namedQuery);
            }

            if (namedSchema == null) {
                namedSchema = getSchemaRepository().get(namedQuery.getSchema());
            }
            // columns in request might just be a subset of defined list
            // for example:
            // - named query 'test' is: select a, b, c from table
            // - clickhouse query: select b, a from jdbc('?','','test')
            // - requested columns: b, a
            ds.executeQuery(rawSchema, namedQuery, namedSchema != null ? namedSchema.getColumns() : parser.getTable(),
                    params, writer);
        } else {
            // columnsInfo could be different from what we responded earlier, so let's parse
            // it again
            TableDefinition queryColumns = namedSchema != null ? namedSchema.getColumns() : parser.getTable();
            // unfortunately default values will be lost between two requests, so we have to
            // add it back...
            List<ColumnDefinition> additionalColumns = new ArrayList<ColumnDefinition>();
            if (params.showDatasourceColumn()) {
                additionalColumns.add(new ColumnDefinition(TableDefinition.COLUMN_DATASOURCE, DataType.Str, true,
                        DEFAULT_LENGTH, DEFAULT_PRECISION, DEFAULT_SCALE, null, ds.getId(), null));
            }
            if (params.showCustomColumns()) {
                additionalColumns.addAll(ds.getCustomColumns());
            }

            queryColumns.updateValues(additionalColumns);

            ds.executeQuery(namedSchema == null ? rawSchema : Utils.EMPTY_STRING, parser.getNormalizedQuery(),
                    normalizedQuery, queryColumns, params, writer);
        }

        if (log.isDebugEnabled()) {
            log.debug("Completed execution in {} ms.", System.currentTimeMillis() - executionStartTime);
        }

        resp.end();
    }

    // https://github.com/ClickHouse/ClickHouse/blob/bee5849c6a7dba20dbd24dfc5fd5a786745d90ff/programs/odbc-bridge/MainHandler.cpp#L169
    private void handleWrite(RoutingContext ctx) {
        final Repository<NamedDataSource> manager = getDataSourceRepository();
        final QueryParser parser = QueryParser.fromRequest(ctx, manager, true);

        final HttpServerResponse resp = ctx.response().setChunked(true);

        if (log.isTraceEnabled()) {
            log.trace("About to execute mutation...");
        }

        QueryParameters params = parser.getQueryParameters();
        NamedDataSource ds = getDataSource(manager, parser.getConnectionString(), params.isDebug());
        LogContext.setDataSource(ds == null ? parser.getConnectionString() : ds.getId());
        params = ds == null ? params : ds.newQueryParameters(params);

        final String generatedQuery = parser.getRawQuery();

        String normalizedQuery = parser.getNormalizedQuery();
        LogContext.setSchema(parser.getRawSchema());
        if (log.isDebugEnabled()) {
            log.debug("Generated query:\n{}\nNormalized query:\n{}", generatedQuery, normalizedQuery);
        }

        // try if it's a named query first
        NamedQuery namedQuery = getQueryRepository().get(normalizedQuery);
        // in case the "query" is a local file...
        normalizedQuery = ds.loadSavedQueryAsNeeded(normalizedQuery, params);
        LogContext.setQuery(normalizedQuery);

        // TODO: use named schema as table name?

        String table = parser.getRawQuery();
        if (namedQuery != null) {
            table = parser.extractTable(ds.loadSavedQueryAsNeeded(namedQuery.getQuery(), params));
        } else {
            table = parser.extractTable(ds.loadSavedQueryAsNeeded(normalizedQuery, params));
        }
        LogContext.setTable(table);

        ResponseWriter writer = new ResponseWriter(resp, parser.getStreamOptions(),
                ds.getWriteTimeout(params.getTimeout()));

        ds.executeMutation(parser.getRawSchema(), table, parser.getTable(), params, ByteBuffer.wrap(ctx.getBody()),
                writer);

        if (writer.isOpen()) {
            resp.end(ByteBuffer.asBuffer(WRITE_RESPONSE));
        }
    }

    private Repository<NamedDataSource> getDataSourceRepository() {
        return getRepositoryManager().getRepository(NamedDataSource.class);
    }

    private Repository<NamedSchema> getSchemaRepository() {
        return getRepositoryManager().getRepository(NamedSchema.class);
    }

    private Repository<NamedQuery> getQueryRepository() {
        return getRepositoryManager().getRepository(NamedQuery.class);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> Extension<T> getExtension(Class<? extends T> clazz) {
        String className = Objects.requireNonNull(clazz).getName();

        Extension<T> ext = null;

        for (Extension<?> e : this.extensions) {
            if (e.getProviderClass().getName().equals(className)) {
                ext = (Extension<T>) e;
            }
        }

        return ext;
    }

    @Override
    public RepositoryManager getRepositoryManager() {
        return this.repos;
    }

    @Override
    public void registerConfigLoader(String configPath, Consumer<JsonObject> consumer) {
        final String path = Paths.get(CONFIG_PATH, configPath).toString();

        log.info("Start to monitor configuration file(s) at [{}]", path);

        ConfigRetriever retriever = ConfigRetriever.create(vertx,
                new ConfigRetrieverOptions().setScanPeriod(this.scanInterval)
                        .addStore(new ConfigStoreOptions().setType("directory")
                                .setConfig(new JsonObject().put("path", path).put("filesets", new JsonArray()
                                        .add(new JsonObject().put("pattern", "*.json").put("format", "json"))))));

        retriever.getConfig(action -> {
            if (action.succeeded()) {
                vertx.executeBlocking(promise -> {
                    consumer.accept(action.result());
                }, true, res -> {
                    if (!res.succeeded()) {
                        log.error("Failed to load configuration", res.cause());
                    }
                });
            } else {
                log.warn("Not able to load configuration from [{}] due to {}", path, action.cause().getMessage());
            }
        });

        retriever.listen(change -> {
            log.info("Configuration change in [{}] detected", path);

            vertx.executeBlocking(promise -> {
                consumer.accept(change.getNewConfiguration());
            }, true, res -> {
                if (!res.succeeded()) {
                    log.error("Failed to reload configuration", res.cause());
                }
            });
        });
    }

    public static void main(String[] args) {
        startTime = System.currentTimeMillis();

        VertxOptions options = new VertxOptions(Utils.loadJsonFromFile(Paths
                .get(CONFIG_PATH,
                        Utils.getConfiguration("vertx.json", "VERTX_CONFIG_FILE", "jdbc-bridge.vertx.config.file"))
                .toString()));

        Object metricRegistry = Utils.getDefaultMetricRegistry();
        // only MicroMeter is supported at this point
        if (metricRegistry instanceof MeterRegistry) {
            MeterRegistry registry = (MeterRegistry) metricRegistry;
            new ClassLoaderMetrics().bindTo(registry);
            new JvmGcMetrics().bindTo(registry);
            new JvmMemoryMetrics().bindTo(registry);
            new JvmThreadMetrics().bindTo(registry);
            new ProcessorMetrics().bindTo(registry);
            new UptimeMetrics().bindTo(registry);

            options.setMetricsOptions(
                    new MicrometerMetricsOptions().setPrometheusOptions(new VertxPrometheusOptions().setEnabled(true))
                            .setMicrometerRegistry(registry).setEnabled(true));
        }

        // https://github.com/eclipse-vertx/vert.x/blob/master/src/main/generated/io/vertx/core/VertxOptionsConverter.java
        Vertx vertx = Vertx.vertx(options);

        vertx.deployVerticle(new JdbcBridgeVerticle());
    }
}
