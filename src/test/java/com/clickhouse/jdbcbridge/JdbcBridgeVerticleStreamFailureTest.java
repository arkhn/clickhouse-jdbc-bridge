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

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertThrows;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import io.vertx.ext.web.handler.TimeoutHandler;

/**
 * Runs the handlers of {@link JdbcBridgeVerticle} behind a real HTTP server: the
 * closing of the connection cannot be seen on a mocked response.
 */
public class JdbcBridgeVerticleStreamFailureTest {

    private static final int QUERY_TIMEOUT_MS = 200;

    private Vertx vertx;

    @BeforeMethod(groups = { "unit" })
    public void setUp() {
        vertx = Vertx.vertx();
    }

    @AfterMethod(alwaysRun = true)
    public void tearDown() throws Exception {
        await(vertx.close());
    }

    @Test(groups = { "unit" })
    public void failureBeforeTheFirstRowReturnsTheErrorMessage() throws Exception {
        HttpClientResponse response = post(ctx -> {
            throw new IllegalStateException("source refused the query");
        });

        assertEquals(response.statusCode(), 500);
        assertEquals(await(response.body()).toString(), "source refused the query");
    }

    @Test(groups = { "unit" })
    public void failureAfterTheFirstRowsClosesTheConnection() throws Exception {
        HttpClientResponse response = post(ctx -> {
            ctx.response().setChunked(true).write("first rows");
            throw new IllegalStateException("source connection lost");
        });

        assertEquals(response.statusCode(), 200);
        assertThrows(ExecutionException.class, () -> await(response.body()));
    }

    @Test(groups = { "unit" })
    public void streamLongerThanTheQueryTimeoutIsNotCut() throws Exception {
        HttpClientResponse response = post(ctx -> {
            ctx.response().setChunked(true).write("first rows,");
            sleep(3 * QUERY_TIMEOUT_MS);
            ctx.response().end("last rows");
        });

        assertEquals(await(response.body()).toString(), "first rows,last rows");
    }

    @Test(groups = { "unit" })
    public void failureAfterTheQueryTimeoutStillClosesTheConnection() throws Exception {
        HttpClientResponse response = post(ctx -> {
            ctx.response().setChunked(true).write("first rows");
            sleep(3 * QUERY_TIMEOUT_MS);
            throw new IllegalStateException("source connection lost");
        });

        assertThrows(ExecutionException.class, () -> await(response.body()));
    }

    @Test(groups = { "unit" })
    public void resumedReadIsRefusedWithoutRunningTheQuery() throws Exception {
        AtomicInteger executions = new AtomicInteger();

        HttpClientResponse response = post(ctx -> {
            executions.incrementAndGet();
            ctx.response().end("rows");
        }, "bytes=1048576-");

        assertEquals(response.statusCode(), 501);
        assertEquals(executions.get(), 0);
    }

    @Test(groups = { "unit" })
    public void rangeFromTheFirstByteStillRunsTheQuery() throws Exception {
        HttpClientResponse response = post(ctx -> ctx.response().end("rows"), "bytes=0-");

        assertEquals(response.statusCode(), 200);
        assertEquals(await(response.body()).toString(), "rows");
    }

    private HttpClientResponse post(Handler<RoutingContext> query) throws Exception {
        return post(query, null);
    }

    /** Sends a request to a server that runs {@code query} like the "/" route of the bridge. */
    private HttpClientResponse post(Handler<RoutingContext> query, String range) throws Exception {
        Router router = Router.router(vertx);
        router.route().failureHandler(JdbcBridgeVerticle::errorHandler);
        router.post("/").handler(TimeoutHandler.create(QUERY_TIMEOUT_MS))
                .handler(JdbcBridgeVerticle::rejectResumedRead).blockingHandler(query, false);
        HttpServer server = await(vertx.createHttpServer().requestHandler(router).listen(0));

        return await(vertx.createHttpClient()
                .request(HttpMethod.POST, server.actualPort(), "localhost", "/")
                .compose(request -> {
                    if (range != null) {
                        request.putHeader("Range", range);
                    }
                    return request.send();
                })
                .compose(response -> {
                    response.body();
                    return Future.succeededFuture(response);
                }));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
