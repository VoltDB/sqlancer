#!/usr/bin/env bash
#
# Checks SET SECURITY = ON | OFF (16.1, ENG-29740) on a running cluster whose security is on. While security is off
# everyone may do anything, so it cannot run beside SQLancer's oracles: run-sqlancer.sh --security runs it once
# SQLancer has ended. It leaves security on, and drops the table, role and users it makes.
#
# Usage: voltdb/check-set-security.sh --voltdb <dir> --port <client port> --user <administrator> --password <password>
#        [-- <more sqlcmd options>]
# Exit code: 0 every check passed, 1 one failed (its output says which), 2 bad usage, 3 the version has no SQL users.

set -u

voltdb_home=
port=
admin=
admin_password=
sqlcmd_args=()
while [ $# -gt 0 ]; do
    case $1 in
    --voltdb) voltdb_home=$2; shift 2 ;;
    --port) port=$2; shift 2 ;;
    --user) admin=$2; shift 2 ;;
    --password) admin_password=$2; shift 2 ;;
    --) shift; sqlcmd_args=("$@"); break ;;
    *) sed -n '3,10s/^# \{0,1\}//p' "$0" >&2; exit 2 ;;
    esac
done
[ -x "$voltdb_home/bin/sqlcmd" ] && [ -n "$port" ] && [ -n "$admin" ] || {
    sed -n '3,10s/^# \{0,1\}//p' "$0" >&2
    exit 2
}

checks=0
failed=0

# sql USER PASSWORD STATEMENT: what sqlcmd prints for it; without a user if USER is empty
sql() {
    local login=()
    [ -n "$1" ] && login=(--user="$1" --password="$2")
    echo "$3" | "$voltdb_home/bin/sqlcmd" --servers=localhost --port="$port" ${login[@]+"${login[@]}"} \
        ${sqlcmd_args[@]+"${sqlcmd_args[@]}"} 2>&1
}

# expect WHAT PATTERN USER PASSWORD STATEMENT: the statement's output must match the pattern
expect() {
    local what=$1 pattern=$2 output
    shift 2
    # another catalog or user change may still be running: it is repeated for up to 30 s
    for _ in $(seq 1 30); do
        output=$(sql "$@")
        echo "$output" | grep -qE "in progress|retry later" || break
        sleep 1
    done
    checks=$((checks + 1))
    if echo "$output" | grep -qE "$pattern"; then
        echo "ok: $what: ${1:-(no user)}: $3"
    else
        failed=$((failed + 1))
        echo "FAILED: $what: ${1:-(no user)}: $3: expected '$pattern', got:"
        echo "$output" | grep -v '^ *$' | sed 's/^/    /'
    fi
}
as_admin() { expect "$1" "$2" "$admin" "$admin_password" "$3"; }
as_user() { expect "$1" "$2" setsec_user pw "$3"; }
as_nobody() { expect "$1" "$2" "" "" "$3"; }

done_='Command succeeded'
not_permitted='does not have .*permission'
one_row='Returned 1 rows'

# security on again and nothing left, however the script ends: while security is off anyone may do it
cleanup() {
    sql "$admin" "$admin_password" "ALTER USER \"$admin\" ACCOUNT UNLOCK;" >/dev/null
    sql "$admin" "$admin_password" "SET SECURITY = ON;" >/dev/null
    for s in "DROP USER setsec_user IF EXISTS;" "DROP USER setsec_new IF EXISTS;" "DROP ROLE setsec_role IF EXISTS;" \
        "DROP TABLE SETSEC_T IF EXISTS;"; do
        sql "$admin" "$admin_password" "$s" >/dev/null
    done
}

if ! sql "$admin" "$admin_password" "exec @SystemCatalog USERS;" | grep -q LOCKED; then
    echo "This version has no SQL users: nothing to check"
    exit 3
fi
trap cleanup EXIT

as_admin "set up" "$done_" "CREATE TABLE SETSEC_T (A INTEGER NOT NULL);"
as_admin "set up" "$done_" "CREATE ROLE setsec_role WITH SQLREAD;"
as_admin "set up" "$done_" "CREATE USER setsec_user PASSWORD 'pw' ROLES setsec_role;"

# on: the user may only read, nobody logs in without a user, and only an administrator may change it
as_user "security is on" "$one_row" "SELECT COUNT(*) FROM SETSEC_T;"
as_user "security is on" "$not_permitted" "INSERT INTO SETSEC_T VALUES (1);"
as_nobody "security is on" "Authentication rejected" "SELECT COUNT(*) FROM SETSEC_T;"
as_user "only an administrator turns it off" "$not_permitted" "SET SECURITY = OFF;"
as_nobody "a refused SET SECURITY = OFF changes nothing" "Authentication rejected" "SELECT COUNT(*) FROM SETSEC_T;"
as_admin "on when it is on" "$done_" "SET SECURITY = ON;"

# off: everyone may do anything, without a user too, and the users can still be changed
as_admin "off" "$done_" "SET SECURITY = OFF;"
as_user "security is off" "$one_row" "INSERT INTO SETSEC_T VALUES (1);"
as_nobody "security is off" "$one_row" "INSERT INTO SETSEC_T VALUES (2);"
as_nobody "security is off" "$done_" "CREATE USER setsec_new PASSWORD 'pw2' ROLES setsec_role;"
as_admin "off when it is off" "$done_" "SET SECURITY = OFF;"

# it cannot be turned on without an administrator who can log in (ENG-31041)
as_nobody "the only administrator may be locked while security is off" "$done_" "ALTER USER \"$admin\" ACCOUNT LOCK;"
as_nobody "no usable administrator" "needs a user with the ADMIN permission" "SET SECURITY = ON;"
as_nobody "security is still off" "$one_row" "INSERT INTO SETSEC_T VALUES (3);"
as_nobody "a usable administrator again" "$done_" "ALTER USER \"$admin\" ACCOUNT UNLOCK;"

# on again: as before, with the user made while it was off
as_nobody "on" "$done_" "SET SECURITY = ON;"
as_nobody "security is on again" "Authentication rejected" "SELECT COUNT(*) FROM SETSEC_T;"
as_user "security is on again" "$not_permitted" "INSERT INTO SETSEC_T VALUES (4);"
expect "the user made while security was off" "$one_row" setsec_new pw2 "SELECT COUNT(*) FROM SETSEC_T;"
expect "the user made while security was off" "$not_permitted" setsec_new pw2 "INSERT INTO SETSEC_T VALUES (5);"
as_admin "the rows written while security was off, and no others" "^ *3 *$" "SELECT COUNT(*) FROM SETSEC_T;"

echo "SET SECURITY checks: $checks; failed: $failed"
[ "$failed" -eq 0 ]
