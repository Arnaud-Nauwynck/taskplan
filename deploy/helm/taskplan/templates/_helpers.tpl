{{- define "taskplan.name" -}}
{{- default .Chart.Name .Values.nameOverride | trunc 63 | trimSuffix "-" -}}
{{- end -}}

{{- define "taskplan.fullname" -}}
{{- if .Values.fullnameOverride -}}
{{- .Values.fullnameOverride | trunc 63 | trimSuffix "-" -}}
{{- else if contains (include "taskplan.name" .) .Release.Name -}}
{{- .Release.Name | trunc 63 | trimSuffix "-" -}}
{{- else -}}
{{- printf "%s-%s" .Release.Name (include "taskplan.name" .) | trunc 63 | trimSuffix "-" -}}
{{- end -}}
{{- end -}}

{{- define "taskplan.serverName" -}}
{{- printf "%s-server" (include "taskplan.fullname" . | trunc 56 | trimSuffix "-") -}}
{{- end -}}

{{- define "taskplan.labels" -}}
helm.sh/chart: {{ printf "%s-%s" .Chart.Name .Chart.Version | quote }}
app.kubernetes.io/name: {{ include "taskplan.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/version: {{ .Chart.AppVersion | quote }}
app.kubernetes.io/managed-by: {{ .Release.Service }}
{{- end -}}

{{- define "taskplan.serverSelectorLabels" -}}
app.kubernetes.io/name: {{ include "taskplan.name" . }}
app.kubernetes.io/instance: {{ .Release.Name }}
app.kubernetes.io/component: server
{{- end -}}

{{- define "taskplan.postgres" -}}
{{- if eq .Values.storage.backend "postgresql" -}}true{{- end -}}
{{- end -}}

{{- define "taskplan.replicas" -}}
{{- if kindIs "invalid" .Values.server.replicas -}}
{{- ternary 2 1 (eq .Values.storage.backend "postgresql") -}}
{{- else -}}
{{- int .Values.server.replicas -}}
{{- end -}}
{{- end -}}

{{/* Whether the chart creates a Secret from inline values. */}}
{{- define "taskplan.createSecret" -}}
{{- $s := .Values.secrets -}}
{{- $inline := and (not $s.existingSecret) (or $s.apiKeyPepper $s.tokenSigningKeys $s.bootstrapToken) -}}
{{- $password := and (include "taskplan.postgres" .) .Values.storage.postgresql.password (not .Values.storage.postgresql.existingSecret) -}}
{{- if or $inline $password -}}true{{- end -}}
{{- end -}}

{{/* Name of the Secret holding the server secrets; empty when there is none. */}}
{{- define "taskplan.secretName" -}}
{{- $s := .Values.secrets -}}
{{- if $s.existingSecret -}}
{{- $s.existingSecret -}}
{{- else if or $s.apiKeyPepper $s.tokenSigningKeys $s.bootstrapToken -}}
{{- include "taskplan.serverName" . -}}
{{- end -}}
{{- end -}}

{{- define "taskplan.validate" -}}
{{- if not (has .Values.storage.backend (list "file" "postgresql")) -}}
{{- fail "storage.backend must be file or postgresql" -}}
{{- end -}}
{{- if and (eq .Values.storage.backend "file") (gt (int (include "taskplan.replicas" .)) 1) -}}
{{- fail "the file backend supports a single replica: set server.replicas=1 or storage.backend=postgresql" -}}
{{- end -}}
{{- if include "taskplan.postgres" . -}}
{{- $pg := .Values.storage.postgresql -}}
{{- if not $pg.url -}}
{{- fail "storage.postgresql.url is required with the postgresql backend" -}}
{{- end -}}
{{- if not (or $pg.existingSecret $pg.password) -}}
{{- fail "storage.postgresql.existingSecret or storage.postgresql.password is required with the postgresql backend" -}}
{{- end -}}
{{- $s := .Values.secrets -}}
{{- if and (not $s.existingSecret) (not (and $s.apiKeyPepper $s.tokenSigningKeys $s.bootstrapToken)) -}}
{{- fail "postgresql replicas must share secrets: set secrets.existingSecret, or all of secrets.apiKeyPepper, secrets.tokenSigningKeys and secrets.bootstrapToken" -}}
{{- end -}}
{{- end -}}
{{- if and .Values.oidc.issuerUri (not .Values.oidc.audience) -}}
{{- fail "oidc.audience is required when oidc.issuerUri is set" -}}
{{- end -}}
{{- end -}}
