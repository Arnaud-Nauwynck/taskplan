# taskplan Helm chart

`deploy/helm/taskplan` installs the server and, optionally, workspace runners. All values are documented in
[`values.yaml`](taskplan/values.yaml). Chart tests (lint and template, no cluster needed): `make helm-test`.

| Part | Objects |
| --- | --- |
| Server, `storage.backend=file` | Deployment (1 replica, `Recreate`), ReadWriteOnce PVC, Service |
| Server, `storage.backend=postgresql` | Deployment (2 replicas by default, rolling update), Service |
| `ingress.enabled` | Ingress |
| `serviceMonitor.enabled` | ServiceMonitor (needs the Prometheus Operator CRDs) |
| Each entry of `runner.pools` | StatefulSet with one PVC per pod (git mirror and slots), headless Service |

## Images

No image is published. Build them and push them to your registry:

```sh
make image          # taskplan-server:<version>
make image-runner   # taskplan-runner:<version>
```

Set `server.image.repository` and `runner.image.repository` accordingly. The runner image has Java, git, ssh and the
`taskplan` command only: extend it with the toolchains and agent commands (for example `claude`) your tasks use.

## Secrets

| Secret key | Content |
| --- | --- |
| `api-key-pepper` | hex string that salts API key hashes; changing it invalidates every API key |
| `token-signing-keys.jwks` | private RSA keys (JWKS) that sign scoped tokens |
| `bootstrap-token` | token of the break-glass administrator `user:admin` |

With the file backend all three are optional (the server generates them on its volume and prints the bootstrap token once
in its log). With PostgreSQL the replicas must share them. To create them, let a throw-away local server generate the
signing keys:

```sh
tmp=$(mktemp -d)
java -jar server/target/taskplan-server.jar --taskplan.data-dir="$tmp" --server.address=127.0.0.1
# once it has started, stop it with Ctrl-C
kubectl create secret generic taskplan-secrets \
  --from-literal=api-key-pepper="$(openssl rand -hex 32)" \
  --from-file=token-signing-keys.jwks="$tmp/security/token-signing-keys.jwks" \
  --from-literal=bootstrap-token="tp_$(openssl rand -hex 24)"
rm -rf "$tmp"
```

## PostgreSQL (e.g. Azure Database for PostgreSQL)

Create an empty database and a user that owns it; the server migrates the schema on start.

```sh
kubectl create secret generic taskplan-db --from-literal=password='...'
helm install taskplan deploy/helm/taskplan \
  --set storage.backend=postgresql \
  --set storage.postgresql.url='jdbc:postgresql://myserver.postgres.database.azure.com:5432/taskplan?sslmode=require' \
  --set storage.postgresql.username=taskplan \
  --set storage.postgresql.existingSecret=taskplan-db \
  --set secrets.existingSecret=taskplan-secrets
```

`Idempotency-Key` records are kept in the database, so every replica recognises a retried create. One limit remains with
several replicas: API rate-limit buckets are kept per replica, so the effective limits grow with the replica count.

## OIDC and Ingress

```yaml
oidc:
  issuerUri: https://login.microsoftonline.com/<tenant>/v2.0
  audience: api://taskplan
  clientId: <public client id of the UI>
ingress:
  enabled: true
  className: nginx
  host: taskplan.example.com
  tls: {enabled: true, secretName: taskplan-tls}
```

The default ingress annotations (long timeouts, no buffering, for watch streams) are for ingress-nginx; replace them for
another controller.

## Runners

A runner needs the API key of a service account bound to the role `runner`, and its `workspace-pool` must exist in the
plan. Both need a running server, so install the server first, then:

```sh
kubectl port-forward svc/taskplan-server 8080:8080 &
API=http://localhost:8080/api/v1/plans
post() { curl -sS -H "Authorization: Bearer $ADMIN" -H 'Content-Type: application/json' "$API/$1" -d "$2"; }
post root/service-account '{"id":"runner"}'
post root/role-binding '{"id":"runner","subjects":[{"kind":"service-account","name":"runner"}],"roleRef":"runner"}'
post root/api-key '{"id":"runner-key","serviceAccount":"runner"}'   # "secret" is shown only in this response
kubectl create secret generic taskplan-runner --from-literal=token='tp_...'
post root/plan '{"id":"demo"}'
post demo/workspace-pool '{"id":"java","min":1,"max":4,"template":{"repository":"https://example.com/repo.git","baseRef":"main"}}'
```

```yaml
runner:
  tokenSecret: {name: taskplan-runner}
  pools:
    - name: java
      pool: java
      plan: demo
      replicas: 2
      slots: 2
      storage: {size: 50Gi}
```

```sh
helm upgrade taskplan deploy/helm/taskplan --reuse-values -f runners.yaml
```

Pods are the runners' hosts (`--host` is the pod name), so a restarted pod takes its workspaces and warm checkouts back.
The claims are not deleted when a StatefulSet is scaled down or the release uninstalled. Git credentials go in through
`extraVolumes`, `extraVolumeMounts` and `env`.

## Metrics

`/actuator/prometheus` requires a bearer token. Create a service account and API key as above (no role binding needed),
store the key in a Secret, then set `serviceMonitor.enabled=true` and `serviceMonitor.tokenSecret.name`.

## Smoke test on kind

For minikube, replace the two `kind` commands by `minikube start` and `minikube image load taskplan-server.tar`.

```sh
make image CONTAINER_ENGINE=podman IMAGE=localhost/taskplan-server:smoke
podman save -o taskplan-server.tar localhost/taskplan-server:smoke
KIND_EXPERIMENTAL_PROVIDER=podman kind create cluster --name taskplan
KIND_EXPERIMENTAL_PROVIDER=podman kind load image-archive taskplan-server.tar --name taskplan

helm install taskplan deploy/helm/taskplan \
  --set server.image.repository=localhost/taskplan-server --set server.image.tag=smoke
kubectl rollout status deploy/taskplan-server --timeout=180s
TOKEN=$(kubectl logs deploy/taskplan-server | grep 'bootstrap admin token' | grep -o 'tp_[A-Za-z0-9_-]*' | head -n 1)
kubectl port-forward svc/taskplan-server 8080:8080 &
curl -fsS localhost:8080/actuator/health
curl -fsS -H "Authorization: Bearer $TOKEN" localhost:8080/api/v1/info

kubectl delete pod -l app.kubernetes.io/component=server   # data and token survive on the volume
kubectl rollout status deploy/taskplan-server --timeout=180s

KIND_EXPERIMENTAL_PROVIDER=podman kind delete cluster --name taskplan
rm -f taskplan-server.tar
```
