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
package com.clickhouse.jdbcbridge.impl;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertThrows;

import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.logging.Logger;

import org.testng.annotations.Test;

/**
 * A single driver jar that cannot be instantiated (e.g. a missing transitive
 * dependency) must not prevent the bridge from resolving every other driver.
 */
public class JdbcDataSourceFindDriverTest {

    public static class BrokenDriver extends StubDriver {
        public BrokenDriver() {
            throw new NoClassDefFoundError("org/slf4j/LoggerFactory");
        }
    }

    public static class AcceptingDriver extends StubDriver {
        @Override
        public boolean acceptsURL(String url) {
            return url.startsWith("jdbc:findtest:");
        }
    }

    private static ClassLoader loaderWithProviders(Class<?>... providers) throws Exception {
        Path root = Files.createTempDirectory("find-driver-");
        Path services = root.resolve("META-INF/services");
        Files.createDirectories(services);
        StringBuilder sb = new StringBuilder();
        for (Class<?> p : providers) {
            sb.append(p.getName()).append('\n');
        }
        Files.write(services.resolve(Driver.class.getName()), sb.toString().getBytes(StandardCharsets.UTF_8));
        return new URLClassLoader(new URL[] { root.toUri().toURL() },
                JdbcDataSourceFindDriverTest.class.getClassLoader());
    }

    @Test(groups = { "unit" })
    public void skipsProviderThatCannotBeInstantiated() throws Exception {
        ClassLoader loader = loaderWithProviders(BrokenDriver.class, AcceptingDriver.class);

        Driver d = JdbcDataSource.findDriver(loader, "jdbc:findtest:db", "ds");

        assertEquals(d.getClass(), AcceptingDriver.class);
    }

    @Test(groups = { "unit" })
    public void failsWhenNoDriverAccepts() throws Exception {
        ClassLoader loader = loaderWithProviders(BrokenDriver.class);

        assertThrows(IllegalStateException.class,
                () -> JdbcDataSource.findDriver(loader, "jdbc:findtest:db", "ds"));
    }

    public abstract static class StubDriver implements Driver {
        @Override
        public Connection connect(String url, Properties info) {
            return null;
        }

        @Override
        public boolean acceptsURL(String url) throws SQLException {
            return false;
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
