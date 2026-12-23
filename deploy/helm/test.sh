#!/bin/sh
# helm lint and helm template tests of the taskplan chart. Run with `make helm-test`; needs helm, no cluster.
set -eu

chart=$(CDPATH= cd -- "$(dirname -- "$0")/taskplan" && pwd)
helm=${HELM:-helm}
out=$(mktemp)
trap 'rm -f "$out"' EXIT
failures=0

fail() {
    echo "FAIL: $*" >&2
    failures=$((failures + 1))
}

render() {
    name=$1
    shift
    if ! "$helm" template tp "$chart" --namespace test "$@" >"$out" 2>&1; then
        fail "$name: helm template failed: $(cat "$out")"
    fi
}

has() {
    grep -q -F -e "$2" "$out" || fail "$1: expected '$2'"
}

hasnot() {
    if grep -q -F -e "$2" "$out"; then fail "$1: unexpected '$2'"; fi
}

# rejects <name> <expected message> <helm args...>
rejects() {
    name=$1
    message=$2
    shift 2
    if "$helm" template tp "$chart" "$@" >"$out" 2>&1; then
        fail "$name: rendered, but should be rejected"
    else
        has "$name" "$message"
    fi
}

pg="--set storage.backend=postgresql
    --set storage.postgresql.url=jdbc:postgresql://db:5432/taskplan
    --set storage.postgresql.username=taskplan
    --set storage.postgresql.existingSecret=db
    --set secrets.existingSecret=tp-secrets"
pool="--set runner.tokenSecret.name=runner-token
    --set runner.pools[0].name=java
    --set runner.pools[0].pool=java-pool
    --set runner.pools[0].plan=demo"

"$helm" lint --strict "$chart" || fail "lint: defaults"
# shellcheck disable=SC2086
"$helm" lint --strict "$chart" $pg $pool --set ingress.enabled=true || fail "lint: postgresql, runners, ingress"

render defaults
has defaults "kind: PersistentVolumeClaim"
has defaults "type: Recreate"
has defaults "replicas: 1"
hasnot defaults "kind: Secret"
hasnot defaults "kind: StatefulSet"
hasnot defaults "kind: Ingress"
hasnot defaults "kind: ServiceMonitor"
hasnot defaults "install-secrets"

# shellcheck disable=SC2086
render postgresql $pg
has postgresql "replicas: 2"
has postgresql "type: RollingUpdate"
has postgresql 'value: "jdbc:postgresql://db:5432/taskplan"'
has postgresql "TASKPLAN_STORE_POSTGRES_PASSWORD"
has postgresql "TASKPLAN_SECURITY_BOOTSTRAPTOKEN"
has postgresql "install-secrets"
hasnot postgresql "kind: PersistentVolumeClaim"

# Without secrets.* the replicas share generated ones through the database.
# shellcheck disable=SC2086
render postgresql-shared $pg --set secrets.existingSecret=
has postgresql-shared "replicas: 2"
hasnot postgresql-shared "kind: Secret"
hasnot postgresql-shared "install-secrets"
hasnot postgresql-shared "TASKPLAN_SECURITY_BOOTSTRAPTOKEN"

render inline-secrets --set secrets.apiKeyPepper=00ff --set secrets.tokenSigningKeys=jwks --set secrets.bootstrapToken=tp_x
has inline-secrets "kind: Secret"
has inline-secrets 'api-key-pepper: "00ff"'
has inline-secrets "checksum/secret"

render no-persistence --set storage.persistence.enabled=false
hasnot no-persistence "kind: PersistentVolumeClaim"

render oidc --set oidc.issuerUri=https://issuer.example --set oidc.audience=taskplan
has oidc "TASKPLAN_OIDC_ISSUERURI"

render ingress --set ingress.enabled=true --set ingress.host=tp.example.org --set ingress.tls.enabled=true
has ingress "kind: Ingress"
has ingress "tp.example.org"

render monitor --set serviceMonitor.enabled=true --set serviceMonitor.tokenSecret.name=scrape
has monitor "kind: ServiceMonitor"
has monitor "path: /actuator/prometheus"

# shellcheck disable=SC2086
render runners $pool --set runner.pools[0].slots=3 --set runner.pools[0].labels.team=core
has runners "kind: StatefulSet"
has runners "name: tp-taskplan-runner-java"
has runners '- "java-pool"'
has runners '- "3"'
has runners '- "team=core"'
has runners 'value: "http://tp-taskplan-server:8080"'
has runners "volumeClaimTemplates:"

# shellcheck disable=SC2086
render runners-zero $pool --set runner.pools[0].replicas=0
has runners-zero "replicas: 0"

rejects backend "storage.backend must be" --set storage.backend=sqlite
rejects file-replicas "single replica" --set server.replicas=2
rejects pg-url "storage.postgresql.url is required" --set storage.backend=postgresql
# shellcheck disable=SC2086
rejects pg-password "storage.postgresql.existingSecret or storage.postgresql.password is required" $pg \
    --set storage.postgresql.existingSecret=
rejects oidc-audience "oidc.audience is required" --set oidc.issuerUri=https://issuer.example
rejects monitor-token "serviceMonitor.tokenSecret.name is required" --set serviceMonitor.enabled=true
# shellcheck disable=SC2086
rejects runner-token "runner.tokenSecret.name is required" $pool --set runner.tokenSecret.name=

if [ "$failures" -ne 0 ]; then
    echo "helm tests: $failures failure(s)" >&2
    exit 1
fi
echo "helm tests: ok"
