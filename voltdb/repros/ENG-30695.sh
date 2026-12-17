#!/bin/bash
: <<'HEADER'
-- ticket: ENG-30695
-- summary: A user whose masked password (plaintext false) is given in lowercase hex can never log in, and VoltDB gives no warning
HEADER
# The runner's env: VOLTDB_HOME, PORT_BASE, WORKDIR. 1 node, security on. The configuration given to voltdb init has an
# administrator and two users with the password pw1 masked as its SHA-256 digest (plaintext false), one in uppercase hex,
# one in lowercase. (16.1 on, the first start moves them into the user storage; @SetYamlConfiguration no longer adds
# users.) Exit 0 if the uppercase one logs in and the lowercase one is refused (the bug), 1 if both log in, 2 on an error.
set -u
V=$VOLTDB_HOME; W=$WORKDIR/maskedcase; P=$PORT_BASE
rm -rf "$W"; mkdir -p "$W"
port() { echo $((P + $1)); }
# sha256sum where there is one (Linux: the lab's Rocky 8 agents have no shasum), shasum on macOS
sha256() { if command -v sha256sum >/dev/null; then sha256sum; else shasum -a 256; fi; }
lower=$(printf pw1 | sha256 | cut -c1-64)
[ ${#lower} -eq 64 ] || { echo "no SHA-256 digest of the password: '$lower'"; exit 2; }
upper=$(echo "$lower" | tr a-f A-F)
cat >"$W/d.xml" <<XML
<?xml version="1.0"?>
<deployment><cluster sitesperhost="2" kfactor="0"/><httpd enabled="false"/>
<security enabled="true" provider="hash"/>
<users><user name="admin" password="admin" roles="administrator"/>
<user name="upper" password="$upper" plaintext="false" roles="user"/>
<user name="lower" password="$lower" plaintext="false" roles="user"/></users></deployment>
XML
"$V/bin/voltdb" init --force -D "$W/n0" -C "$W/d.xml" ${VOLTDB_LICENSE:+--license "$VOLTDB_LICENSE"} >"$W/init.log" 2>&1 || exit 2
(nohup "$V/bin/voltdb" start -D "$W/n0" -H "localhost:$(port 2)" --client=$(port 0) --admin=$(port 1) --internal=$(port 2) \
    --zookeeper=$(port 3) --replication=$(port 4) --metrics=$(port 5) >"$W/start.log" 2>&1 & echo $! >"$W/n0.pid")
cleanup() { kill -9 "$(cat "$W/n0.pid" 2>/dev/null)" 2>/dev/null; }
trap cleanup EXIT
for _ in $(seq 1 180); do grep -q "Server completed initialization" "$W/start.log" 2>/dev/null && break; sleep 1; done
grep -q "Server completed initialization" "$W/start.log" || exit 2
sql() { "$V/bin/sqlcmd" --port=$(port 0) "$@" 2>&1; }
login() { echo "exec @Ping;" | sql --user=$1 --password=pw1 | grep -q "Authentication rejected" && echo refused || echo "logged in"; }
up=$(login upper); lo=$(login lower)
echo "digest in uppercase: $up; in lowercase: $lo"
[ "$up" = "logged in" ] || exit 2
[ "$lo" = refused ]
