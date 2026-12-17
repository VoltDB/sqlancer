package sqlancer.voltdb.oracle;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.voltdb.VoltTable;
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
import sqlancer.voltdb.VoltDBErrors;
import sqlancer.voltdb.VoltDBOptions;
import sqlancer.voltdb.VoltDBProvider.VoltDBGlobalState;

/**
 * The SQL statements that configure users and roles (16.1, ENG-29740), with --security: CREATE, ALTER and DROP USER,
 * GRANT and REVOKE ROLE, CREATE and DROP ROLE, GRANT and REVOKE PERMISSION, GRANT and REVOKE EXECUTE, and the refusals
 * of SET SECURITY.
 * <p>
 * Each check makes a table, two procedures, two roles and one or two users of its own, then runs a few random changes,
 * alone or several in a batch, as the administrator or as one of the users. It keeps a model of what the statements
 * should have done, which also says whether VoltDB must refuse a statement and why. After every change, accepted or
 * refused:
 * <ul>
 * <li>{@code @SystemCatalog USERS} and {@code ROLES} must list exactly the model's users and roles;</li>
 * <li>each user must log in with its password, unless it is locked or expired;</li>
 * <li>each user's session, opened before the change, must be allowed exactly what its roles allow: a query, a change,
 * the table's procedures, each of the two procedures, and a statement only administrators may run;</li>
 * <li>the session of a user that was dropped must be refused everything.</li>
 * </ul>
 * LOGIN checks logins, with wrong passwords too, and that the only administrator cannot be taken away. SET SECURITY =
 * OFF would let every other oracle's user do anything, so run-sqlancer.sh checks it once SQLancer has ended
 * (voltdb/check-set-security.sh). On a version without SQL users the oracle does nothing.
 */
public class VoltDBUserStatementOracle implements TestOracle<VoltDBGlobalState> {

    private static final AtomicLong NEXT = new AtomicLong();
    private static final AtomicLong CHECKS = new AtomicLong();
    private static final AtomicLong APPLIED = new AtomicLong();
    private static final AtomicLong REFUSED = new AtomicLong();
    private static final AtomicLong NOT_PERMITTED = new AtomicLong();
    private static final AtomicLong CALLS_ALLOWED = new AtomicLong();
    private static final AtomicLong CALLS_REFUSED = new AtomicLong();
    private static final AtomicLong LOGINS = new AtomicLong();

    // what VoltDB answers a user who lacks the permission for a call or a statement
    private static final String NO_PERMISSION = "does not have .*permission";
    private static final String OWN_BATCH = "must be in a batch of their own";
    private static final String INVALID_USER_STATEMENT = "Invalid user statement; the syntax is: ";
    private static final String NO_SUCH = "does not exist";
    private static final String USER_ROLE = "user";
    private static final String ADMINISTRATOR_ROLE = "administrator";
    // what a user name may end with: the plain ones need no double quotes
    private static final String[] NAME_ENDS = { "", "", "", ".x", "$y", "_z", "-a", "@b.com", "'c", "\"d", ";e", "--f",
            "/*g", "\\h", "é", "?i" };
    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z0-9_.$]+");
    private static final String[] PASSWORD_PARTS = { "a", "B", "7", "x9", "Qr", "_", "'", "\"", ";", "--", "/*", "*/",
            "?", "\\", "%", "é", "," };
    // a literal with a backslash before a quote is taken apart differently when its batch is split into statements, so
    // such a password is sent as a parameter
    private static final Pattern BACKSLASH_BEFORE_QUOTE = Pattern.compile("(?s).*\\\\('.*|$)");

    private final VoltDBGlobalState state;
    private String lastQuery;

    // of the current check
    private String prefix;
    private String table;
    private String[] procedures;
    private List<String> roleNames;
    private List<String> userNames;
    private Model model;
    private Client admin;
    // the users' sessions, by name in lower case
    private final Map<String, Client> sessions = new HashMap<>();
    private final List<String> history = new ArrayList<>();

    static {
        Runtime.getRuntime().addShutdownHook(new Thread(
                () -> System.out.println("USERDDL checks: " + CHECKS + "; batches applied: " + APPLIED + "; refused: "
                        + REFUSED + "; refused to a user without ADMIN: " + NOT_PERMITTED + "; calls allowed: "
                        + CALLS_ALLOWED + "; calls refused: " + CALLS_REFUSED + "; logins: " + LOGINS)));
    }

    /** VoltDB's permissions, in the order in which {@code @SystemCatalog ROLES} lists them. */
    private enum Permission {
        ADMIN, ALLPROC, COMPOUNDPROC, DEFAULTPROC, DEFAULTPROCREAD, SQL, SQLREAD;

        // the permission with those it includes
        Set<Permission> expanded() {
            switch (this) {
            case ADMIN:
                return EnumSet.allOf(Permission.class);
            case SQL:
                return EnumSet.of(SQL, SQLREAD, DEFAULTPROC, DEFAULTPROCREAD);
            case SQLREAD:
                return EnumSet.of(SQLREAD, DEFAULTPROCREAD);
            case DEFAULTPROC:
                return EnumSet.of(DEFAULTPROC, DEFAULTPROCREAD);
            case COMPOUNDPROC:
                return EnumSet.of(COMPOUNDPROC, ALLPROC);
            default:
                return EnumSet.of(this);
            }
        }

        static Set<Permission> expanded(Set<Permission> named) {
            Set<Permission> all = EnumSet.noneOf(Permission.class);
            named.forEach(p -> all.addAll(p.expanded()));
            return all;
        }
    }

    private static final class User {
        final String name;
        String password;
        final Set<String> roles = new TreeSet<>();
        String expires;
        boolean locked;

        User(String name, String password) {
            this.name = name;
            this.password = password;
        }

        User copy() {
            User u = new User(name, password);
            u.roles.addAll(roles);
            u.expires = expires;
            u.locked = locked;
            return u;
        }

        boolean mayLogIn() {
            return !locked && (expires == null || !LocalDate.parse(expires).isBefore(LocalDate.now()));
        }
    }

    /** The users, roles and grants the cluster should have: this check's, and the two built-in roles. */
    private static final class Model {
        // by name in lower case; each role with the permissions it was given by name
        final Map<String, User> users = new TreeMap<>();
        final Map<String, Set<Permission>> roles = new TreeMap<>();
        // each procedure's roles
        final Map<String, Set<String>> execute = new TreeMap<>();
        // the roles the current batch dropped
        final Set<String> dropped = new TreeSet<>();

        Model copy() {
            Model m = new Model();
            users.forEach((k, u) -> m.users.put(k, u.copy()));
            roles.forEach((k, p) -> m.roles.put(k, copyOf(p)));
            execute.forEach((k, r) -> m.execute.put(k, new TreeSet<>(r)));
            return m;
        }

        Set<Permission> permissions(User user) {
            Set<Permission> all = EnumSet.noneOf(Permission.class);
            user.roles.forEach(r -> all.addAll(Permission.expanded(roles.get(r))));
            return all;
        }

        // why the batch must be refused for a role it dropped and did not create again, or null
        String droppedRoleProblem() {
            for (String role : dropped) {
                if (!roles.containsKey(role) && (execute.values().stream().anyMatch(r -> r.contains(role))
                        || users.values().stream().anyMatch(u -> u.roles.contains(role)))) {
                    return "is (allowed by procedures|held by users)";
                }
            }
            return null;
        }
    }

    private static Set<Permission> copyOf(Set<Permission> permissions) {
        Set<Permission> copy = EnumSet.noneOf(Permission.class);
        copy.addAll(permissions);
        return copy;
    }

    /**
     * One statement, and what it does to the model: null, or the error (a pattern) with which VoltDB must refuse it.
     */
    private static final class Change {
        final String sql;
        final List<Object> params;
        final Function<Model, String> effect;
        // for ALTER USER ... PASSWORD, the user's name in lower case, else null
        final String passwordOf;

        Change(String sql, List<Object> params, Function<Model, String> effect, String passwordOf) {
            this.sql = sql;
            this.params = params;
            this.effect = effect;
            this.passwordOf = passwordOf;
        }

        Change(String sql, Function<Model, String> effect) {
            this(sql, Collections.emptyList(), effect, null);
        }
    }

    public VoltDBUserStatementOracle(VoltDBGlobalState state) {
        this.state = state;
    }

    @Override
    public void check() throws Exception {
        if (!state.getDbmsSpecificOptions().security) {
            throw new IgnoreMeException();
        }
        synchronized (VoltDBConfigOracle.LOCK) {
            if (!VoltDBLoginOracle.hasSqlUsers((VoltDBConnection) state.getConnection())) {
                throw new IgnoreMeException();
            }
            admin = open(state.getOptions().getUserName(), state.getOptions().getPassword());
            try {
                createOwn();
                boolean done = false;
                try {
                    int steps = 3 + (int) Randomly.getNotCachedInteger(0, 5);
                    for (int i = 0; i < steps; i++) {
                        step();
                        verify();
                    }
                    done = true;
                } finally {
                    if (!done) {
                        // the failure being thrown matters, not one of the cleanup
                        dropAll();
                    }
                }
                String problem = dropAll();
                if (problem != null) {
                    throw failure("should succeed; it failed: " + problem);
                }
                model.users.clear();
                model.roles.keySet().retainAll(Arrays.asList(USER_ROLE, ADMINISTRATOR_ROLE));
                verify();
                CHECKS.incrementAndGet();
            } finally {
                for (Client c : sessions.values()) {
                    c.close();
                }
                sessions.clear();
                admin.close();
            }
        }
    }

    // --- the check's own table, procedures, roles and users
    // ---------------------------------------------------------------

    private void createOwn() throws Exception {
        history.clear();
        prefix = "ud" + NEXT.incrementAndGet();
        table = state.getDatabaseName().toUpperCase(Locale.ROOT) + "_UD_T";
        procedures = new String[] { table + "_READ", table + "_WRITE" };
        roleNames = Arrays.asList(prefix + Randomly.fromOptions("_a", ".a", "$a"), prefix + "b");
        userNames = Arrays.asList(prefix + Randomly.fromOptions(NAME_ENDS), prefix + "v");
        model = new Model();
        model.roles.put(ADMINISTRATOR_ROLE, EnumSet.of(Permission.ADMIN));
        model.roles.put(USER_ROLE, EnumSet.of(Permission.SQL, Permission.ALLPROC));

        Model next = model.copy();
        List<String> ddl = new ArrayList<>();
        ddl.add("CREATE TABLE " + table + " (A INTEGER NOT NULL PRIMARY KEY)");
        ddl.add("PARTITION TABLE " + table + " ON COLUMN A");
        for (String role : roleNames) {
            Change create = createRole(role, false, permissions());
            create.effect.apply(next);
            ddl.add(create.sql);
        }
        for (int i = 0; i < procedures.length; i++) {
            List<String> allowed = Randomly.subset(roleNames);
            next.execute.put(procedures[i], new TreeSet<>(allowed));
            ddl.add("CREATE PROCEDURE " + procedures[i]
                    + (allowed.isEmpty() ? "" : " ALLOW " + String.join(", ", allowed)) + " AS "
                    + (i == 0 ? "SELECT COUNT(*) FROM " + table : "DELETE FROM " + table + " WHERE A < 0"));
        }
        String problem = run(admin, "the administrator", String.join("; ", ddl) + ";");
        if (problem != null) {
            dropAll();
            throw failure("should succeed; it failed: " + problem);
        }
        model = next;
        int users = Randomly.getBoolean() ? 1 : 2;
        List<Change> create = new ArrayList<>();
        for (int i = 0; i < users; i++) {
            create.add(createUser(userNames.get(i), false, Randomly.subset(existingRoles())));
        }
        try {
            change(admin, null, create);
            verify();
        } catch (AssertionError | Exception e) {
            dropAll();
            throw e;
        }
    }

    // null, or why it failed
    private String dropAll() throws IOException {
        String problem = run(admin, "the administrator",
                userNames.stream().map(u -> "DROP USER " + quoted(u) + " IF EXISTS").collect(Collectors.joining("; "))
                        + ";");
        String ddl = run(admin, "the administrator", "DROP PROCEDURE " + procedures[0] + " IF EXISTS; DROP PROCEDURE "
                + procedures[1] + " IF EXISTS; DROP TABLE " + table + " IF EXISTS; "
                + roleNames.stream().map(r -> "DROP ROLE " + r + " IF EXISTS").collect(Collectors.joining("; ")) + ";");
        return problem == null ? ddl : problem;
    }

    // --- random changes ----------------------------------------------------------------------------------------------

    private void step() throws Exception {
        String user = null;
        Client client = admin;
        if (!sessions.isEmpty() && Randomly.getBooleanWithRatherLowProbability()) {
            user = Randomly.fromList(new ArrayList<>(sessions.keySet()));
            client = sessions.get(user);
        }
        switch (Randomly.fromOptions(0, 0, 0, 1, 1, 1, 2)) {
        case 0:
            change(client, user, batch(this::userChange));
            break;
        case 1:
            change(client, user, batch(this::roleChange));
            break;
        default:
            refused(client, user);
            break;
        }
        if (user != null && Randomly.getBoolean()) {
            ownPassword(user);
        }
    }

    private interface Changes {
        Change next();
    }

    // one or several random statements, two times in three ones that VoltDB must accept
    private List<Change> batch(Changes changes) {
        int size = Randomly.getBoolean() ? 1 : 2 + (int) Randomly.getNotCachedInteger(0, 3);
        boolean valid = Randomly.fromOptions(true, true, false);
        List<Change> batch = new ArrayList<>();
        for (int tries = 0; batch.size() < size && tries < 50; tries++) {
            batch.add(changes.next());
            if (valid && error(batch, model.copy()) != null) {
                batch.remove(batch.size() - 1);
            }
        }
        if (batch.isEmpty()) {
            batch.add(changes.next());
        }
        return batch;
    }

    // applies a batch to a model: null, or the error with which VoltDB must refuse the whole batch
    private static String error(List<Change> batch, Model next) {
        for (Change c : batch) {
            String error = c.effect.apply(next);
            if (error != null) {
                return error;
            }
        }
        return next.droppedRoleProblem();
    }

    // runs a batch as the administrator (user is null) or a user, which must do what the model says: all or nothing
    private void change(Client client, String user, List<Change> batch) throws Exception {
        Model next = model.copy();
        String error = error(batch, next);
        if (user != null && !isAdmin(user) && !batch.stream().allMatch(c -> user.equals(c.passwordOf))) {
            if (error != null && state.getDbmsSpecificOptions().avoidKnownBugs) {
                // ENG-30627: DDL is compiled before the user's permission is checked, so the user may get the
                // statement's own error
                error = error + "|" + NO_PERMISSION;
            } else {
                error = NO_PERMISSION;
            }
            NOT_PERMITTED.incrementAndGet();
        }
        Object[] call = new Object[1 + batch.stream().mapToInt(c -> c.params.size()).sum()];
        call[0] = batch.stream().map(c -> c.sql).collect(Collectors.joining(";" + space())) + ";";
        int i = 1;
        for (Change c : batch) {
            for (Object p : c.params) {
                call[i++] = p;
            }
        }
        expect(client, user, error, call);
        if (error == null) {
            APPLIED.incrementAndGet();
            model = next;
        } else {
            REFUSED.incrementAndGet();
        }
    }

    private boolean isAdmin(String user) {
        return model.permissions(model.users.get(user)).contains(Permission.ADMIN);
    }

    // a user may change its own password, whatever its permissions
    private void ownPassword(String user) throws Exception {
        if (model.users.containsKey(user)) {
            List<Change> own = new ArrayList<>();
            own.add(alterPassword(model.users.get(user).name));
            if (Randomly.getBoolean()) {
                own.add(alterPassword(model.users.get(user).name));
            }
            change(sessions.get(user), user, own);
        }
    }

    private void expect(Client client, String user, String error, Object... call) throws IOException {
        String got = run(client, user == null ? "the administrator" : "the user " + user, call);
        if (error == null && got != null) {
            throw failure("should succeed; it failed: " + got);
        }
        if (error != null && got == null) {
            throw failure("should be refused (" + error + "); it succeeded");
        }
        if (error != null && !Pattern.compile("(?s).*(" + error + ").*").matcher(got).matches()) {
            throw failure("should be refused (" + error + "); it failed otherwise: " + got);
        }
    }

    private Change userChange() {
        String name = Randomly.getBooleanWithRatherLowProbability() ? prefix + "nosuch" : Randomly.fromList(userNames);
        String key = key(name);
        switch (Randomly.fromOptions(0, 0, 1, 2, 3, 4, 5, 5, 6, 6)) {
        case 0:
            return createUser(Randomly.fromList(userNames), Randomly.getBoolean(), someRoles());
        case 1:
            return alterPassword(name);
        case 2:
            List<Object> params = new ArrayList<>();
            String expires = Randomly.getBoolean() ? null : date();
            String value;
            if (Randomly.getBoolean()) {
                value = "?";
                params.add(expires);
            } else {
                value = expires == null ? "NULL" : "'" + expires + "'";
            }
            return new Change(words("ALTER", "USER", reference(name), "EXPIRES", value), params,
                    m -> withUser(m, key, u -> {
                        u.expires = expires;
                        return null;
                    }), null);
        case 3:
            boolean lock = Randomly.getBoolean();
            return new Change(words("ALTER", "USER", reference(name), "ACCOUNT", lock ? "LOCK" : "UNLOCK"),
                    m -> withUser(m, key, u -> {
                        u.locked = lock;
                        return null;
                    }));
        case 4:
            boolean ifExists = Randomly.getBoolean();
            return new Change(
                    ifExists ? words("DROP", "USER", reference(name), "IF", "EXISTS")
                            : words("DROP", "USER", reference(name)),
                    m -> m.users.remove(key) != null || ifExists ? null : NO_SUCH);
        case 5:
            String granted = someRole();
            return new Change(words("GRANT", "ROLE", anyCase(granted), "TO", "USER", reference(name)),
                    m -> withUser(m, key, u -> {
                        if (!m.roles.containsKey(granted)) {
                            return NO_SUCH;
                        }
                        return u.roles.add(granted) ? null : "already has role";
                    }));
        default:
            String revoked = someRole();
            return new Change(words("REVOKE", "ROLE", anyCase(revoked), "FROM", "USER", reference(name)),
                    m -> withUser(m, key, u -> u.roles.remove(revoked) ? null : "does not have role"));
        }
    }

    private static String withUser(Model m, String key, Function<User, String> change) {
        User user = m.users.get(key);
        return user == null ? NO_SUCH : change.apply(user);
    }

    private Change createUser(String name, boolean ifNotExists, List<String> roles) {
        List<Object> params = new ArrayList<>();
        String password = password();
        String passwordClause = passwordClause(password, params);
        String expires = Randomly.getBooleanWithRatherLowProbability() ? date() : null;
        boolean locked = Randomly.getBooleanWithRatherLowProbability();
        List<String> clauses = new ArrayList<>();
        if (!roles.isEmpty()) {
            clauses.add(words("ROLES", roles.stream().map(VoltDBUserStatementOracle::anyCase)
                    .collect(Collectors.joining(Randomly.fromOptions(",", ", ", " ,\n")))));
        }
        if (locked) {
            clauses.add(words("ACCOUNT", "LOCK"));
        }
        if (expires != null) {
            clauses.add(words("EXPIRES", "'" + expires + "'"));
        }
        Collections.shuffle(clauses, new java.util.Random(Randomly.getNotCachedInteger(0, Integer.MAX_VALUE)));
        List<String> all = new ArrayList<>(Arrays.asList("CREATE", "USER"));
        if (ifNotExists) {
            all.addAll(Arrays.asList("IF", "NOT", "EXISTS"));
        }
        String spelled = anyCase(name);
        all.add(PLAIN_NAME.matcher(spelled).matches() && Randomly.getBoolean() ? spelled : quoted(spelled));
        all.add(passwordClause);
        all.addAll(clauses);
        return new Change(words(all.toArray(new String[0])), params, m -> {
            if (m.users.containsKey(key(name))) {
                return ifNotExists ? null : "already exists";
            }
            Set<String> seen = new HashSet<>();
            for (String role : roles) {
                if (!seen.add(role)) {
                    return "is listed more than once";
                }
                if (!m.roles.containsKey(role)) {
                    return NO_SUCH;
                }
            }
            User user = new User(spelled, password);
            user.roles.addAll(roles);
            user.expires = expires;
            user.locked = locked;
            m.users.put(key(name), user);
            return null;
        }, null);
    }

    private Change alterPassword(String name) {
        List<Object> params = new ArrayList<>();
        String password = password();
        return new Change(words("ALTER", "USER", reference(name), passwordClause(password, params)), params,
                m -> withUser(m, key(name), u -> {
                    u.password = password;
                    return null;
                }), key(name));
    }

    private Change roleChange() {
        String role = Randomly.getBooleanWithRatherLowProbability()
                ? Randomly.fromOptions(prefix + "nosuch", USER_ROLE, ADMINISTRATOR_ROLE) : Randomly.fromList(roleNames);
        switch (Randomly.fromOptions(0, 1, 2, 2, 3, 3, 4, 4, 5, 5)) {
        case 0:
            return createRole(Randomly.fromList(roleNames), Randomly.getBoolean(), permissions());
        case 1:
            boolean ifExists = Randomly.getBoolean();
            return new Change("DROP ROLE " + anyCase(role) + (ifExists ? " IF EXISTS" : ""), m -> {
                if (!m.roles.containsKey(role)) {
                    return ifExists ? null : NO_SUCH;
                }
                if (isBuiltIn(role)) {
                    return "may not drop the built-in role";
                }
                m.roles.remove(role);
                m.dropped.add(role);
                return null;
            });
        case 2:
        case 3:
            boolean grant = Randomly.getBoolean();
            Permission p = Randomly.fromOptions(Permission.values());
            return new Change(words(grant ? "GRANT" : "REVOKE", "PERMISSION", spelled(p), grant ? "TO" : "FROM", "ROLE",
                    anyCase(role)), m -> withRole(m, role, named -> {
                        if (grant) {
                            return named.add(p) ? null : "already has permission";
                        }
                        return named.remove(p) ? null : "does not have permission";
                    }));
        default:
            boolean allow = Randomly.getBoolean();
            String procedure = Randomly.getBooleanWithRatherLowProbability()
                    ? Randomly.fromOptions(table + ".insert", "@Ping", table + "_NOSUCH")
                    : Randomly.fromOptions(procedures);
            return new Change(words(allow ? "GRANT" : "REVOKE", "EXECUTE", "ON", "PROCEDURE", procedure,
                    allow ? "TO" : "FROM", "ROLE", anyCase(role)), m -> {
                        Set<String> roles = m.execute.get(procedure);
                        if (roles == null) {
                            return "is a table procedure|is a system procedure|Procedure .* does not exist";
                        }
                        return withRole(m, role, named -> {
                            if (allow) {
                                return roles.add(role) ? null : "is already granted EXECUTE";
                            }
                            return roles.remove(role) ? null : "was not granted EXECUTE";
                        });
                    });
        }
    }

    private static String withRole(Model m, String role, Function<Set<Permission>, String> change) {
        Set<Permission> named = m.roles.get(role);
        if (named == null) {
            return NO_SUCH;
        }
        return isBuiltIn(role) ? "cannot be changed" : change.apply(named);
    }

    private static boolean isBuiltIn(String role) {
        return USER_ROLE.equals(role) || ADMINISTRATOR_ROLE.equals(role);
    }

    private static Change createRole(String role, boolean ifNotExists, List<Permission> permissions) {
        return new Change("CREATE ROLE " + (ifNotExists ? "IF NOT EXISTS " : "") + anyCase(role)
                + (permissions.isEmpty() ? "" : " WITH " + permissions.stream().map(VoltDBUserStatementOracle::spelled)
                        .collect(Collectors.joining(Randomly.fromOptions(",", ", ")))),
                m -> {
                    if (m.roles.containsKey(role)) {
                        return ifNotExists ? null : "already exists";
                    }
                    Set<Permission> named = EnumSet.noneOf(Permission.class);
                    named.addAll(permissions);
                    m.roles.put(role, named);
                    return null;
                });
    }

    // statements VoltDB must refuse whatever the users and roles are, each with the error an administrator gets
    private void refused(Client client, String user) throws IOException {
        String u = quoted(Randomly.fromList(userNames));
        String r = Randomly.fromList(roleNames);
        String create = "CREATE USER " + prefix + "new PASSWORD ";
        Object[][] statements = {
                // user statements beside others
                { OWN_BATCH, "DROP USER " + u + " IF EXISTS; DROP ROLE " + r + " IF EXISTS;" },
                { OWN_BATCH, "CREATE ROLE " + prefix + "new; " + create + "'x';" },
                { OWN_BATCH, "DELETE FROM " + table + "; DROP USER " + u + " IF EXISTS;" },
                { OWN_BATCH, "ALTER USER " + u + " ACCOUNT LOCK; SELECT COUNT(*) FROM " + table + ";" },
                // their parameters
                { "have more \\? parameters than", create + "? EXPIRES ?;", "x" },
                { "parameters, but \\d+ values were given", create + "?;", "x", "y" },
                { "must be a string", create + "?;", 7 }, { "password cannot be NULL", create + "?;", null },
                { "cannot be NULL in CREATE USER", create + "'x' EXPIRES ?;", null },
                // their literals
                { "password was masked", create + "'***';" },
                { "password hash was masked", create.replace("PASSWORD ", "PASSWORD HASH ") + "'***';" },
                { "password cannot contain spaces", create + "'x y';" },
                { "64 hexadecimal digits", "ALTER USER " + u + " PASSWORD HASH '" + sha256("x").substring(1) + "';" },
                { "64 hexadecimal digits", "ALTER USER " + u + " PASSWORD HASH '" + sha256("x").substring(1) + "g';" },
                { "must be a date", create + "'x' EXPIRES '2099-02-30';" },
                { "must be a date", "ALTER USER " + u + " EXPIRES ?;", "01/02/2099" },
                { "user name cannot be empty", "CREATE USER \"\" PASSWORD 'x';" },
                { "user name cannot be empty", "CREATE USER \"" + prefix + " new\" PASSWORD 'x';" },
                // their syntax
                { INVALID_USER_STATEMENT + "CREATE USER", "CREATE USER " + prefix + "new ROLES " + r + ";" },
                { INVALID_USER_STATEMENT + "CREATE USER", create + "'x' ACCOUNT UNLOCK;" },
                { INVALID_USER_STATEMENT + "CREATE USER", create + "'x' ROLES;" },
                { "EXPIRES may appear only once", create + "'x' EXPIRES '2099-01-01' EXPIRES '2099-01-01';" },
                { "ROLES may appear only once", create + "'x' ROLES " + r + " ROLES " + r + ";" },
                { "ACCOUNT LOCK may appear only once", create + "'x' ACCOUNT LOCK ACCOUNT LOCK;" },
                { INVALID_USER_STATEMENT + "ALTER USER", "ALTER USER " + u + " ROLES " + r + ";" },
                { INVALID_USER_STATEMENT + "DROP USER", "DROP USER IF EXISTS " + u + ";" },
                { INVALID_USER_STATEMENT + "GRANT ROLE", "GRANT ROLE " + r + " TO " + u + ";" },
                { INVALID_USER_STATEMENT + "REVOKE ROLE", "REVOKE ROLE " + r + " TO USER " + u + ";" },
                // roles
                { "Invalid permission", "CREATE ROLE " + prefix + "new WITH SQL, NOSUCH;" },
                { "Invalid CREATE ROLE statement", "CREATE ROLE " + prefix + "new WITH;" },
                { "Invalid permission", "GRANT PERMISSION NOSUCH TO ROLE " + r + ";" },
                { "Invalid GRANT PERMISSION statement", "GRANT PERMISSION SQL, SQLREAD TO ROLE " + r + ";" },
                { "Invalid GRANT PERMISSION statement", "GRANT PERMISSION SQL TO USER " + r + ";" },
                { "Invalid REVOKE PERMISSION statement", "REVOKE PERMISSION SQL TO ROLE " + r + ";" },
                { "Invalid GRANT EXECUTE statement", "GRANT EXECUTE ON " + procedures[0] + " TO ROLE " + r + ";" },
                { "Invalid REVOKE EXECUTE statement",
                        "REVOKE EXECUTE ON PROCEDURE " + procedures[0] + " FROM USER " + r + ";" },
                { "DDL mixed with DML", "CREATE ROLE " + prefix + "new; DELETE FROM " + table + ";" },
                // security stays on: only ON is ever asked for
                { "SET SECURITY must be the only statement", "SET SECURITY = ON; CREATE ROLE " + prefix + "new;" },
                { "Unknown global parameter", "SET SECURITY = MAYBE;" } };
        Object[] statement = Randomly.fromOptions(statements);
        String error = (String) statement[0];
        if (user != null && !isAdmin(user)) {
            // which of the two VoltDB checks first is no promise
            error = error + "|" + NO_PERMISSION;
            NOT_PERMITTED.incrementAndGet();
            if (Randomly.getBooleanWithRatherLowProbability()) {
                statement = new Object[] { NO_PERMISSION, "SET SECURITY = ON;" };
                error = NO_PERMISSION;
            }
        }
        expect(client, user, error, Arrays.copyOfRange(statement, 1, statement.length));
        REFUSED.incrementAndGet();
    }

    // --- what the cluster says and allows
    // ------------------------------------------------------------------------------

    private void verify() throws Exception {
        Map<String, String> users = new TreeMap<>();
        for (User u : model.users.values()) {
            users.put(u.name, "roles " + String.join(",", u.roles) + "; expires " + u.expires + "; locked " + u.locked);
        }
        listed("USERS", users);
        Map<String, String> roles = new TreeMap<>();
        for (Map.Entry<String, Set<Permission>> r : model.roles.entrySet()) {
            if (!isBuiltIn(r.getKey())) {
                roles.put(r.getKey(),
                        "permissions "
                                + Permission.expanded(r.getValue()).stream().map(p -> p.name().toLowerCase(Locale.ROOT))
                                        .collect(Collectors.joining(","))
                                + "; procedures "
                                + model.execute.entrySet().stream().filter(e -> e.getValue().contains(r.getKey()))
                                        .map(Map.Entry::getKey).collect(Collectors.joining(",")));
            }
        }
        listed("ROLES", roles);
        for (String user : new ArrayList<>(sessions.keySet())) {
            if (!model.users.containsKey(user)) {
                Client session = sessions.remove(user);
                try {
                    expect(session, user, "was dropped", "SELECT COUNT(*) FROM " + table);
                } finally {
                    session.close();
                }
            }
        }
        for (Map.Entry<String, User> e : model.users.entrySet()) {
            User user = e.getValue();
            boolean open = sessions.containsKey(e.getKey());
            if (!open || Randomly.getBoolean()) {
                Client session = logIn(user);
                if (open && session != null) {
                    session.close();
                } else if (session != null) {
                    sessions.put(e.getKey(), session);
                }
            }
            // a session stays open, and allowed what its user is, when the user is locked or expires
            if (sessions.containsKey(e.getKey())) {
                probe(e.getKey(), user, sessions.get(e.getKey()));
            }
        }
    }

    // @SystemCatalog must list this check's users or roles, and no others of its names
    private void listed(String selector, Map<String, String> expected) throws IOException {
        Map<String, String> actual = new TreeMap<>();
        try {
            VoltTable t = admin.callProcedure("@SystemCatalog", selector).getResults()[0];
            while (t.advanceRow()) {
                String name = t.getString(0);
                // ud1's names, not ud12's
                if (name.toLowerCase(Locale.ROOT).matches("(?s)" + prefix + "(\\D.*)?")) {
                    actual.put(name,
                            "USERS".equals(selector)
                                    ? "roles " + sorted(t.getString("ROLES")) + "; expires " + t.getString("EXPIRES")
                                            + "; locked " + t.getString("LOCKED")
                                    : "permissions " + t.getString("PERMISSIONS") + "; procedures "
                                            + sorted(t.getString("PROCEDURES")));
                }
            }
        } catch (ProcCallException e) {
            throw new IgnoreMeException();
        }
        if (!expected.equals(actual)) {
            throw failure("should leave @SystemCatalog " + selector + " with " + expected + "; it has " + actual);
        }
    }

    // a comma-separated list in this class's order: VoltDB's is by the names in upper case
    private static String sorted(String list) {
        return String.join(",", new TreeSet<>(Arrays.asList(list.split(","))));
    }

    // the user's calls: exactly those that its roles allow
    private void probe(String key, User user, Client session) throws IOException {
        Set<Permission> permissions = model.permissions(user);
        call(key, session, permissions.contains(Permission.SQLREAD), "@AdHoc", "SELECT COUNT(*) FROM " + table);
        call(key, session, permissions.contains(Permission.SQL), "@AdHoc", "DELETE FROM " + table + " WHERE A < 0");
        call(key, session, permissions.contains(Permission.ADMIN), "@AdHoc",
                "DROP USER " + prefix + "nosuch IF EXISTS");
        call(key, session, permissions.contains(Permission.DEFAULTPROCREAD), table + ".select", -1);
        call(key, session, permissions.contains(Permission.DEFAULTPROC), table + ".delete", -1);
        for (String procedure : procedures) {
            call(key, session, permissions.contains(Permission.ALLPROC)
                    || model.execute.get(procedure).stream().anyMatch(user.roles::contains), procedure);
        }
    }

    private void call(String user, Client session, boolean allowed, String procedure, Object... params)
            throws IOException {
        String got = callProcedure(session, procedure, params);
        (allowed ? CALLS_ALLOWED : CALLS_REFUSED).incrementAndGet();
        if (allowed ? got != null : got == null || !got.matches("(?s).*" + NO_PERMISSION + ".*")) {
            throw failure("should leave the user " + user + " " + (allowed ? "allowed" : "refused") + " " + procedure
                    + Arrays.toString(params) + "; it " + (got == null ? "ran" : "failed: " + got)
                    + ". The user has the " + "roles " + model.users.get(user).roles + " and the permissions "
                    + model.permissions(model.users.get(user)));
        }
    }

    // a new login, under the name in any case: the session, or null if the user may not log in and was refused
    private Client logIn(User user) throws Exception {
        String name = anyCase(user.name);
        LOGINS.incrementAndGet();
        try {
            Client session = open(name, user.password);
            if (!user.mayLogIn()) {
                session.close();
                throw failure("should leave the user " + name + " unable to log in (expires " + user.expires
                        + ", locked " + user.locked + "); it logged in");
            }
            return session;
        } catch (IOException e) {
            String m = String.valueOf(e.getMessage());
            if (user.mayLogIn()
                    || !m.matches("(?s).*(Authentication rejected|Account is locked|Account has expired).*")) {
                throw failure("should leave the user " + name + (user.mayLogIn() ? " able" : " unable")
                        + " to log in with the password " + user.password + "; the login failed: " + m);
            }
            return null;
        }
    }

    // --- calls -------------------------------------------------------------------------------------------------------

    private AssertionError failure(String what) {
        return new AssertionError(lastQuery + " " + what + "\nthe check's statements:\n" + String.join("\n", history));
    }

    // a statement through @AdHoc: null, or VoltDB's error
    private String run(Client client, String who, Object... call) throws IOException {
        lastQuery = "[" + who + "] " + call[0]
                + (call.length == 1 ? "" : " with " + Arrays.toString(Arrays.copyOfRange(call, 1, call.length)));
        history.add(lastQuery);
        String error = callProcedure(client, "@AdHoc", call);
        if (error != null) {
            history.add("  -> " + error.split("\n")[0]);
        }
        return error;
    }

    // what VoltDB refuses for a passing reason, such as another thread's DDL, is repeated for up to 60 s
    private static String callProcedure(Client client, String procedure, Object... params) throws IOException {
        long deadline = System.currentTimeMillis() + 60_000;
        while (true) {
            String error;
            try {
                ClientResponse r = client.callProcedure(procedure, params);
                if (r.getStatus() == ClientResponse.SUCCESS) {
                    return null;
                }
                error = String.valueOf(r.getStatusString());
            } catch (ProcCallException e) {
                error = String.valueOf(e.getClientResponse().getStatusString());
            }
            if (!isPassing(error)) {
                return error;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new IgnoreMeException();
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IgnoreMeException();
            }
        }
    }

    private static boolean isPassing(String error) {
        return VoltDBErrors.isRetryable(new SQLException(error)) || error.contains("in progress")
                || error.contains("retry later") || error.contains("by another request meanwhile")
                || error.contains("until every node of the cluster");
    }

    // a session with one node: the users must be the same on every node
    private Client open(String user, String password) throws IOException {
        VoltDBOptions o = state.getDbmsSpecificOptions();
        ClientConfig config = new ClientConfig(user, password);
        if (o.sslTruststore != null && !o.sslTruststore.isBlank()) {
            config.setTrustStore(o.sslTruststore.trim(), "sqlancer");
            config.enableSSL();
        }
        String server = o.servers == null || o.servers.isBlank()
                ? state.getOptions().getHost() + ":" + state.getOptions().getPort()
                : Randomly.fromOptions(o.servers.trim().split("\\s*,\\s*"));
        Client client = ClientFactory.createClient(config);
        boolean connected = false;
        try {
            client.createConnection(server);
            connected = true;
            return client;
        } finally {
            if (!connected) {
                try {
                    client.close();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // --- random values -----------------------------------------------------------------------------------------------

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    private List<String> existingRoles() {
        List<String> roles = new ArrayList<>(model.roles.keySet());
        roles.remove(ADMINISTRATOR_ROLE);
        return roles;
    }

    // the roles of a CREATE USER: none, some, or a list VoltDB must refuse
    private List<String> someRoles() {
        List<String> roles = new ArrayList<>(Randomly.subset(existingRoles()));
        if (Randomly.getBooleanWithRatherLowProbability()) {
            roles.add(someRole());
        }
        return roles;
    }

    private String someRole() {
        return Randomly.getBooleanWithRatherLowProbability()
                ? Randomly.fromOptions(USER_ROLE, ADMINISTRATOR_ROLE, prefix + "nosuch") : Randomly.fromList(roleNames);
    }

    private static List<Permission> permissions() {
        List<Permission> permissions = new ArrayList<>(Randomly.subset(Permission.values()));
        if (permissions.size() > 3) {
            permissions = permissions.subList(0, 2);
        }
        // a permission named twice is as good as once
        if (!permissions.isEmpty() && Randomly.getBooleanWithRatherLowProbability()) {
            permissions = new ArrayList<>(permissions);
            permissions.add(permissions.get(0));
        }
        return permissions;
    }

    private static String spelled(Permission p) {
        String name = p.name();
        if (p == Permission.ADMIN && Randomly.getBoolean()) {
            name = "SYSPROC";
        } else if (p == Permission.SQL && Randomly.getBoolean()) {
            name = "ADHOC";
        }
        return anyCase(name);
    }

    // days away from today, as the server's day may not be this machine's
    private static String date() {
        int days = 2 + (int) Randomly.getNotCachedInteger(0, 4000);
        return LocalDate.now().plusDays(Randomly.getBoolean() ? days : -days).toString();
    }

    private static String anyCase(String s) {
        return Randomly.fromOptions(s, s, s.toUpperCase(Locale.ROOT), s.toLowerCase(Locale.ROOT));
    }

    private static String quoted(String name) {
        return "\"" + name.replace("\"", "\"\"") + "\"";
    }

    // a user's name in a statement: in any case, and in double quotes if it needs them or by chance
    private static String reference(String name) {
        String spelled = anyCase(name);
        return PLAIN_NAME.matcher(spelled).matches() && Randomly.getBoolean() ? spelled : quoted(spelled);
    }

    // the words of a statement, with blanks of any kind or comments between them
    private static String words(String... words) {
        StringBuilder sb = new StringBuilder(words[0]);
        for (int i = 1; i < words.length; i++) {
            sb.append(space()).append(words[i]);
        }
        return sb.toString();
    }

    private static String space() {
        return Randomly.getBooleanWithRatherLowProbability()
                ? Randomly.fromOptions("  ", "\n", "\t", " /* c */ ", " -- c\n") : " ";
    }

    private static String password() {
        int length = (int) Randomly.getNotCachedInteger(0, 12);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < length; i++) {
            sb.append(Randomly.fromOptions(PASSWORD_PARTS));
        }
        return sb.toString();
    }

    // PASSWORD or PASSWORD HASH, with a literal or a parameter
    private static String passwordClause(String password, List<Object> params) {
        boolean hash = Randomly.getBoolean();
        String value = hash ? sha256(password) : password;
        if (hash && Randomly.getBoolean()) {
            value = value.toLowerCase(Locale.ROOT);
        }
        String word = hash ? words("PASSWORD", "HASH") : "PASSWORD";
        if (Randomly.getBoolean() || BACKSLASH_BEFORE_QUOTE.matcher(value).matches()) {
            params.add(value);
            return words(word, "?");
        }
        return words(word, "'" + value.replace("'", "''") + "'");
    }

    private static String sha256(String password) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-256").digest(password.getBytes(StandardCharsets.UTF_8))) {
                sb.append(String.format("%02X", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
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
