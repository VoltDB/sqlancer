package sqlancer.voltdb.oracle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.CallableStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.voltdb.client.Client;
import org.voltdb.client.ClientConfig;
import org.voltdb.client.ClientFactory;
import org.voltdb.client.ClientResponse;
import org.voltdb.client.ProcCallException;

import sqlancer.IgnoreMeException;
import sqlancer.Randomly;
import sqlancer.Reproducer;
import sqlancer.common.oracle.TestOracle;
import sqlancer.voltdb.VoltDBConnection;
import sqlancer.voltdb.VoltDBOptions;
import sqlancer.voltdb.VoltDBProvider.VoltDBGlobalState;

/**
 * Logins and the users changed while the database runs (milestone 46), with --security. Milestone 44's coverage run
 * found the refusals never run: {@code AuthFailedBecause}, the failed-login log lines, user expiry dates, and users
 * changed online.
 * <p>
 * Each check adds a user of its own with CREATE USER (the password in plain text, or as its SHA-256 hash in either
 * case), which {@code @SystemCatalog USERS} must list. The user must log in with its password and be refused with any
 * other, and a user that does not exist must be refused. Then one change: a new password (the old one is refused, the
 * new one logs in), an expiry date (in the past the user is refused, in the future it logs in), a new role, a lock (the
 * user is refused until it is unlocked), or a change VoltDB must refuse (an expiry date that is not a date, a role that
 * does not exist, the only administrator locked, dropped or made a plain user), after which the user must log in as
 * before. Finally the user is dropped and must be refused.
 * <p>
 * Users are SQL users since 16.1 (ENG-29740): the users of the configuration are moved into the user storage once, when
 * the cluster first starts, and ignored from then on. On an earlier version the oracle does nothing.
 */
public class VoltDBLoginOracle implements TestOracle<VoltDBGlobalState> {

    private static final AtomicLong NEXT_USER = new AtomicLong();
    private static final AtomicLong CHECKS = new AtomicLong();
    private static final AtomicLong ACCEPTED = new AtomicLong();
    private static final AtomicLong REFUSED = new AtomicLong();
    private static final AtomicLong CHANGES_REFUSED = new AtomicLong();
    private static final String PASSWORD_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-+!@*";
    private static final String[] ROLES = { "user", "sqlancer_read", "sqlancer_write" };

    static {
        Runtime.getRuntime()
                .addShutdownHook(new Thread(() -> System.out.println("LOGIN checks: " + CHECKS + "; logins accepted: "
                        + ACCEPTED + "; logins refused: " + REFUSED + "; user changes refused: " + CHANGES_REFUSED)));
    }

    private final VoltDBGlobalState state;
    private String lastQuery;

    public VoltDBLoginOracle(VoltDBGlobalState state) {
        this.state = state;
    }

    @Override
    public void check() throws Exception {
        VoltDBOptions o = state.getDbmsSpecificOptions();
        if (!o.security) {
            throw new IgnoreMeException();
        }
        synchronized (VoltDBConfigOracle.LOCK) {
            if (!hasSqlUsers(connection())) {
                throw new IgnoreMeException();
            }
            String user = "login" + NEXT_USER.incrementAndGet();
            String password = password();
            String role = Randomly.fromOptions(ROLES);
            change("CREATE USER " + user + " " + passwordClause(password) + " ROLES " + role);
            try {
                listed(user, role, null, false);
                mustLogIn(user, password);
                mustBeRefused(user, otherThan(password), "a wrong password");
                mustBeRefused(user + "x", password, "a user that does not exist");
                switch (Randomly.fromOptions(Change.values())) {
                case PASSWORD:
                    String newPassword = otherThan(password);
                    change("ALTER USER " + user + " " + passwordClause(newPassword));
                    listed(user, role, null, false);
                    mustBeRefused(user, password, "its old password");
                    mustLogIn(user, newPassword);
                    password = newPassword;
                    break;
                case EXPIRED:
                    String past = LocalDate.now().minusDays(2 + (int) Randomly.getNotCachedInteger(0, 400)).toString();
                    change("ALTER USER " + user + " EXPIRES '" + past + "'");
                    listed(user, role, past, false);
                    mustBeRefused(user, password, "an expiry date in the past, " + past);
                    change("ALTER USER " + user + " EXPIRES NULL");
                    listed(user, role, null, false);
                    mustLogIn(user, password);
                    break;
                case EXPIRES:
                    String later = LocalDate.now().plusDays(2 + (int) Randomly.getNotCachedInteger(0, 4000)).toString();
                    change("ALTER USER " + user + " EXPIRES '" + later + "'");
                    listed(user, role, later, false);
                    mustLogIn(user, password);
                    break;
                case ROLE:
                    String newRole;
                    do {
                        // a role the user has already is refused
                        newRole = Randomly.fromOptions(ROLES);
                    } while (newRole.equals(role));
                    change("GRANT ROLE " + newRole + " TO USER " + user);
                    change("REVOKE ROLE " + role + " FROM USER " + user);
                    listed(user, newRole, null, false);
                    mustLogIn(user, password);
                    break;
                case LOCK:
                    change("ALTER USER " + user + " ACCOUNT LOCK");
                    listed(user, role, null, true);
                    mustBeRefused(user, password, "its account locked");
                    change("ALTER USER " + user + " ACCOUNT UNLOCK");
                    listed(user, role, null, false);
                    mustLogIn(user, password);
                    break;
                case REFUSED:
                    String admin = state.getOptions().getUserName();
                    if (tryChange(Randomly.fromOptions(
                            "ALTER USER " + user + " EXPIRES '" + LocalDate.now().getYear() + "-13-45'",
                            "ALTER USER " + user + " EXPIRES 'tomorrow'",
                            "CREATE USER " + user + " " + passwordClause(otherThan(password)),
                            "GRANT ROLE sqlancer_no_such_role TO USER " + user, "DROP USER " + user + "x",
                            "ALTER USER " + admin + " ACCOUNT LOCK", "DROP USER " + admin,
                            "REVOKE ROLE administrator FROM USER " + admin)) == null) {
                        throw new AssertionError(lastQuery + " should be refused; it succeeded");
                    }
                    CHANGES_REFUSED.incrementAndGet();
                    listed(user, role, null, false);
                    mustLogIn(user, password);
                    break;
                default:
                    throw new AssertionError();
                }
            } finally {
                change("DROP USER " + user);
            }
            if (users().containsKey(user)) {
                throw new AssertionError(
                        "DROP USER " + user + " should remove the user; " + lastQuery + " still lists it");
            }
            mustBeRefused(user, password, "a user that was dropped");
            CHECKS.incrementAndGet();
        }
    }

    private enum Change {
        PASSWORD, EXPIRED, EXPIRES, ROLE, LOCK, REFUSED
    }

    // the password in plain text, or its SHA-256 hash in either case
    private static String passwordClause(String password) {
        if (Randomly.getBoolean()) {
            return "PASSWORD '" + password + "'";
        }
        String hash = sha256(password);
        return "PASSWORD HASH '" + (Randomly.getBoolean() ? hash : hash.toLowerCase(Locale.ROOT)) + "'";
    }

    private static String password() {
        int length = (int) Randomly.getNotCachedInteger(1, 25);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            sb.append(PASSWORD_CHARS.charAt((int) Randomly.getNotCachedInteger(0, PASSWORD_CHARS.length())));
        }
        return sb.toString();
    }

    private static String otherThan(String password) {
        while (true) {
            String other = Randomly.getBoolean() ? password()
                    : password + PASSWORD_CHARS.charAt((int) Randomly.getNotCachedInteger(0, PASSWORD_CHARS.length()));
            if (!other.equals(password)) {
                return other;
            }
        }
    }

    // the SHA-256 digest in uppercase hex, as clients send it
    private static String sha256(String password) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02X", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private void listed(String user, String role, String expires, boolean locked) throws SQLException {
        Map<String, List<String>> users = users();
        List<String> expected = Arrays.asList(role, expires, String.valueOf(locked));
        if (!expected.equals(users.get(user))) {
            throw new AssertionError(lastQuery + " lists the user " + user + " as " + users.get(user)
                    + "; expected the role, expiry date and lock " + expected);
        }
    }

    // the users @SystemCatalog lists, by name, each with its roles, expiry date and lock
    private Map<String, List<String>> users() throws SQLException {
        lastQuery = "@SystemCatalog('USERS')";
        Map<String, List<String>> users = new LinkedHashMap<>();
        try (CallableStatement call = connection().prepareCall("{call @SystemCatalog(?)}")) {
            call.setString(1, "USERS");
            try (ResultSet rs = call.executeQuery()) {
                while (rs.next()) {
                    users.put(rs.getString("USER"),
                            Arrays.asList(rs.getString("ROLES"), rs.getString("EXPIRES"), rs.getString("LOCKED")));
                }
            }
        }
        return users;
    }

    /**
     * Whether the cluster keeps its users in the user storage, where only SQL statements change them (16.1 on):
     * {@code @SystemCatalog USERS} then has the column LOCKED.
     *
     * @param connection
     *            a connection to the cluster
     *
     * @return whether the cluster has SQL users
     *
     * @throws SQLException
     *             if the users cannot be read
     */
    public static boolean hasSqlUsers(VoltDBConnection connection) throws SQLException {
        try (CallableStatement call = connection.prepareCall("{call @SystemCatalog(?)}")) {
            call.setString(1, "USERS");
            try (ResultSet rs = call.executeQuery()) {
                ResultSetMetaData md = rs.getMetaData();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    if ("LOCKED".equalsIgnoreCase(md.getColumnName(i))) {
                        return true;
                    }
                }
                return false;
            }
        }
    }

    /**
     * Runs a user statement (CREATE USER, GRANT ROLE, ...) on this cluster only: through {@code @AdHoc}, as the mirror,
     * an earlier version, has no user statements. A statement VoltDB refuses for a passing reason is repeated for up to
     * 60 s.
     *
     * @param connection
     *            a connection to the cluster, as an administrator
     * @param sql
     *            the statement
     *
     * @throws SQLException
     *             if VoltDB refuses it
     */
    public static void userStatement(VoltDBConnection connection, String sql) throws SQLException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (true) {
            try (CallableStatement call = connection.prepareCall("{call @AdHoc(?)}")) {
                call.setString(1, sql);
                call.execute();
                return;
            } catch (SQLException e) {
                if (!isPassing(e) || System.currentTimeMillis() >= deadline) {
                    throw e;
                }
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IgnoreMeException();
            }
        }
    }

    // another catalog or user change, the configuration's users not moved into the user storage yet, or a node that is
    // down or still runs an earlier version
    private static boolean isPassing(SQLException e) {
        String m = String.valueOf(e.getMessage());
        return m.contains("in progress") || m.contains("retry later") || m.contains("meanwhile")
                || m.contains("every node of the cluster");
    }

    private void change(String sql) throws SQLException {
        String why = tryChange(sql);
        if (why != null) {
            throw new AssertionError(lastQuery + " should succeed; it failed: " + why);
        }
    }

    // null if the change was applied, else why not
    private String tryChange(String sql) throws SQLException {
        lastQuery = sql;
        try {
            userStatement(connection(), sql);
            return null;
        } catch (SQLException e) {
            if (isPassing(e)) {
                throw new IgnoreMeException();
            }
            return String.valueOf(e.getMessage()).split("\n")[0];
        }
    }

    private void mustLogIn(String user, String password) throws Exception {
        lastQuery = "a login as " + user + " with the password " + password;
        Client c = ClientFactory.createClient(config(user, password));
        try {
            c.createConnection(server());
            ClientResponse r = c.callProcedure("@Ping");
            if (r.getStatus() != ClientResponse.SUCCESS) {
                throw new AssertionError(lastQuery + ": @Ping failed: " + r.getStatusString());
            }
        } catch (IOException | ProcCallException e) {
            throw new AssertionError(lastQuery + " should succeed; it failed: " + e.getMessage(), e);
        } finally {
            c.close();
        }
        ACCEPTED.incrementAndGet();
    }

    // the native client, not JDBC: the JDBC driver reports every failed connection as "Unable to connect to the
    // cluster", where the client says why ("Authentication rejected")
    private void mustBeRefused(String user, String password, String why) throws Exception {
        lastQuery = "a login as " + user + " with the password " + password + " (" + why + ")";
        Client c = ClientFactory.createClient(config(user, password));
        try {
            c.createConnection(server());
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (!m.contains("Authentication rejected")) {
                throw new AssertionError(
                        lastQuery + " should be refused for its credentials; it failed otherwise: " + m, e);
            }
            REFUSED.incrementAndGet();
            return;
        } finally {
            c.close();
        }
        throw new AssertionError(lastQuery + " should be refused; it logged in");
    }

    private ClientConfig config(String user, String password) {
        ClientConfig config = new ClientConfig(user, password);
        String truststore = state.getDbmsSpecificOptions().sslTruststore;
        if (truststore != null && !truststore.isBlank()) {
            config.setTrustStore(truststore.trim(), "sqlancer");
            config.enableSSL();
        }
        return config;
    }

    // the first server SQLancer connects to
    private String server() {
        String servers = state.getDbmsSpecificOptions().servers;
        return servers == null || servers.isBlank() ? state.getOptions().getHost() + ":" + state.getOptions().getPort()
                : servers.trim().split(",")[0].trim();
    }

    private VoltDBConnection connection() {
        return (VoltDBConnection) state.getConnection();
    }

    @Override
    public Reproducer<VoltDBGlobalState> getLastReproducer() {
        return null;
    }

    @Override
    public String getLastQueryString() {
        return lastQuery;
    }

}
