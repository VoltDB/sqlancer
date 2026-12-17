import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.concurrent.atomic.AtomicBoolean;

import org.voltdb.VoltTable;
import org.voltdb.client.Client;
import org.voltdb.client.ClientConfig;
import org.voltdb.client.ClientFactory;
import org.voltdb.client.ClientResponse;
import org.voltdb.client.ProcCallException;

/**
 * RemovedUserRepro SERVER JAR ROUNDS [control]: as the administrator sqlancer/sqlancer, one thread loads the classes of JAR with
 * @UpdateClasses and removes them, again and again; the main thread adds a user, logs in as it, removes it, checks that
 * the cluster no longer lists it, and logs in as it again, which must be refused. Users are added and removed with CREATE
 * USER and DROP USER where the cluster has SQL users (16.1 on: @SystemCatalog USERS has the column LOCKED), which
 * ignores the configuration's users, and with @SetYamlConfiguration on an earlier version. Prints BUG and exits 0 at the
 * first removed user that logs in; exits 1 after ROUNDS users without one, and 2 if no added user could log in. With
 * control, no @UpdateClasses.
 */
public class RemovedUserRepro {
    public static void main(String[] args) throws Exception {
        String server = args[0];
        byte[] jar = Files.readAllBytes(Paths.get(args[1]));
        int rounds = Integer.parseInt(args[2]);
        Client admin = ClientFactory.createClient(new ClientConfig("sqlancer", "sqlancer"));
        admin.createConnection(server);
        AtomicBoolean stop = new AtomicBoolean();
        Thread classes = new Thread(() -> {
            Client c = ClientFactory.createClient(new ClientConfig("sqlancer", "sqlancer"));
            try {
                c.createConnection(server);
                while (!stop.get()) {
                    try {
                        c.callProcedure("@UpdateClasses", jar, null);
                        c.callProcedure("@UpdateClasses", null, "repro.*");
                    } catch (ProcCallException e) {
                        // another catalog update in progress: try again
                    }
                }
                c.close();
            } catch (Exception e) {
                e.printStackTrace();
            }
        });
        boolean control = args.length > 3 && args[3].equals("control");
        if (!control) {
            classes.start();
        }
        boolean sqlUsers = false;
        VoltTable listed = admin.callProcedure("@SystemCatalog", "USERS").getResults()[0];
        for (int i = 0; i < listed.getColumnCount(); i++) {
            sqlUsers |= "LOCKED".equalsIgnoreCase(listed.getColumnName(i));
        }
        System.out.println("users changed with " + (sqlUsers ? "CREATE USER and DROP USER" : "@SetYamlConfiguration"));
        int updates = 0;
        int added = 0;
        try {
            for (int i = 1; i <= rounds; i++) {
                String user = "removed" + i;
                String password = "pw" + i;
                if (sqlUsers) {
                    change(admin, "@AdHoc", "CREATE USER " + user + " PASSWORD '" + password + "' ROLES user");
                } else {
                    change(admin, "@SetYamlConfiguration", "",
                            ".users[" + user + "].password=" + password + "\n.users[" + user + "].roles=user");
                }
                // a login may be refused here on an earlier version: the same race can keep the user out of the catalog
                added += logsIn(server, user, password) ? 1 : 0;
                String users;
                if (sqlUsers) {
                    change(admin, "@AdHoc", "DROP USER " + user);
                    users = admin.callProcedure("@SystemCatalog", "USERS").getResults()[0].toFormattedString();
                } else {
                    change(admin, "@SetYamlConfiguration", "", ".users[" + user + "]=null");
                    users = admin.callProcedure("@GetYamlConfiguration", "deployment.users").getResults()[0].fetchRow(0)
                            .getString("DATA");
                }
                if (users.contains(user)) {
                    System.out.println("round " + i + ": the cluster still lists " + user);
                    continue;
                }
                if (logsIn(server, user, password)) {
                    System.out.println("BUG: round " + i + ": " + user + ", removed and no longer listed, logged in and ran "
                            + "@Ping");
                    stop.set(true);
                    if (!control) {
                        classes.join();
                    }
                    System.exit(0);
                }
                updates++;
            }
        } finally {
            stop.set(true);
            if (!control) {
                classes.join();
            }
        }
        System.out.println("no removed user logged in, " + updates + " users, " + added + " of which logged in before");
        System.exit(added == 0 ? 2 : 1);
    }

    // whether the user logs in and runs @Ping; false if its credentials are refused
    private static boolean logsIn(String server, String user, String password) throws Exception {
        Client c = ClientFactory.createClient(new ClientConfig(user, password));
        try {
            c.createConnection(server);
            return c.callProcedure("@Ping").getStatus() == ClientResponse.SUCCESS;
        } catch (Exception e) {
            if (!String.valueOf(e.getMessage()).contains("Authentication rejected")) {
                System.out.println(user + ": login failed otherwise: " + e.getMessage());
            }
            return false;
        } finally {
            c.close();
        }
    }

    // a change of the users, retried while another catalog update is in progress
    private static void change(Client admin, String procedure, Object... args) throws Exception {
        for (int attempt = 0;; attempt++) {
            try {
                admin.callProcedure(procedure, args);
                return;
            } catch (ProcCallException e) {
                String m = String.valueOf(e.getMessage());
                if (attempt > 200 || !m.contains("in progress") && !m.contains("retry later")) {
                    throw e;
                }
                Thread.sleep(20);
            }
        }
    }
}
