// Generates src/app/api/ (models and an HttpClient service) from api/openapi.json.
//
//   node scripts/generate-api.mjs           rewrite the generated files
//   node scripts/generate-api.mjs --check   fail when they are stale
//
// Our own script rather than openapi-typescript or openapi-generator: no dependency to install (openapi-typescript
// does not accept TypeScript 6 yet) and an Angular service, so that HTTP interceptors (login) apply.

import { existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const target = join(root, 'src', 'app', 'api');
const document = JSON.parse(readFileSync(join(root, '..', 'api', 'openapi.json'), 'utf8'));

const SCHEMAS = '#/components/schemas/';
const HEADER = '// Generated from api/openapi.json by `make codegen`. Do not edit.\n';
const METHODS = ['get', 'post', 'put', 'patch', 'delete'];
// A browser watches with EventSource, which takes a URL: these only apply to it.
const WATCH_ONLY = ['watch', 'sinceVersion', 'timeoutSeconds'];
// EventSource sends this header itself.
const AUTOMATIC = ['Last-Event-ID'];

const schemas = document.components.schemas;
const modelName = (name) => name.replace(/^Api_/, '').replaceAll('_', '');
const named = Object.keys(schemas).filter((name) => !name.endsWith('_Body'));
if (new Set(named.map(modelName)).size !== named.length) {
  throw new Error('two schemas map to the same TypeScript name');
}

/** Follows a JSON pointer such as #/components/schemas/Task_Body/$defs/x. */
function resolve(pointer) {
  return pointer
    .slice(2)
    .split('/')
    .reduce((node, part) => node?.[part.replaceAll('~1', '/').replaceAll('~0', '~')], document);
}

const key = (name) => (/^[A-Za-z_$][\w$]*$/.test(name) ? name : JSON.stringify(name));

/** The TypeScript type of a schema; `used` collects the models it names. */
function type(schema, used, depth = 0) {
  if (typeof schema !== 'object' || schema === null || depth > 8) return 'unknown';
  if (schema.$ref) {
    const name = schema.$ref.startsWith(SCHEMAS) ? schema.$ref.slice(SCHEMAS.length) : '';
    if (named.includes(name)) {
      used.add(modelName(name));
      return modelName(name);
    }
    return type(resolve(schema.$ref), used, depth + 1);
  }
  if (schema.const !== undefined) return JSON.stringify(schema.const);
  if (schema.enum) return schema.enum.map((value) => JSON.stringify(value)).join(' | ');
  const union = schema.oneOf ?? schema.anyOf;
  if (union && !schema.type) return union.map((s) => type(s, used, depth + 1)).join(' | ');
  if (Array.isArray(schema.type)) {
    return schema.type.map((t) => type({ ...schema, type: t }, used, depth + 1)).join(' | ');
  }
  switch (schema.type) {
    case 'string':
      return 'string';
    case 'integer':
    case 'number':
      return 'number';
    case 'boolean':
      return 'boolean';
    case 'null':
      return 'null';
    case 'array': {
      const items = type(schema.items, used, depth + 1);
      return items.includes(' | ') ? `(${items})[]` : `${items}[]`;
    }
    case 'object': {
      if (schema.properties) return objectType(schema, used, depth, false);
      const values = schema.additionalProperties;
      return `Record<string, ${typeof values === 'object' ? type(values, used, depth + 1) : 'unknown'}>`;
    }
    default:
      return 'unknown';
  }
}

function objectType(schema, used, depth, open) {
  const indent = '  '.repeat(depth + 1);
  const required = new Set(schema.required ?? []);
  const lines = Object.entries(schema.properties).map(([name, property]) => {
    const comment = property.description
      ? `${indent}/** ${property.description.replaceAll('*/', '* /')} */\n`
      : '';
    const optional = required.has(name) ? '' : '?';
    return `${comment}${indent}${key(name)}${optional}: ${type(property, used, depth + 1)};\n`;
  });
  if (open) lines.push(`${indent}/** Body fields of the type. */\n${indent}[field: string]: unknown;\n`);
  return `{\n${lines.join('')}${'  '.repeat(depth)}}`;
}

function models() {
  const declarations = named.map((name) => {
    const schema = schemas[name];
    const comment = schema.description ? `/** ${schema.description.replaceAll('*/', '* /')} */\n` : '';
    const used = new Set();
    if (schema.type === 'object' && schema.properties) {
      // Resources and their inputs carry the body fields of their type.
      const open = 'labels' in schema.properties;
      return `${comment}export interface ${modelName(name)} ${objectType(schema, used, 0, open)}\n`;
    }
    return `${comment}export type ${modelName(name)} = ${type(schema, used)};\n`;
  });
  return `${HEADER}\n${declarations.join('\n')}`;
}

const parameter = (p) => (p.$ref ? resolve(p.$ref) : p);
const camel = (name) =>
  name
    .split(/[^A-Za-z0-9]+/)
    .map((word, i) => (i === 0 ? word[0].toLowerCase() : word[0].toUpperCase()) + word.slice(1))
    .join('');

/** `name?: type` members of an options argument, or '' when there are none. */
function options(parameters, used) {
  if (parameters.length === 0) return '';
  const members = parameters.map((p) => `${camel(p.name)}?: ${type(p.schema, used)}`);
  return `options: { ${members.join('; ')} } = {}`;
}

const record = (parameters) =>
  `{ ${parameters.map((p) => `${key(p.name)}: options.${camel(p.name)}`).join(', ')} }`;

/** The method or methods of one operation. */
function methods(path, method, operation, shared, used) {
  const all = [...shared, ...(operation.parameters ?? [])].map(parameter);
  const inPath = all.filter((p) => p.in === 'path');
  // A fixed segment (/plans/root/...) has no parameter; the others become arguments.
  const pathArgs = inPath.map((p) => `${camel(p.name)}: string`);
  const url =
    '`${this.base}' +
    path.replaceAll(/\{([^}]+)\}/g, (_, name) => '${encodeURIComponent(' + camel(name) + ')}') +
    '`';
  const query = all.filter((p) => p.in === 'query');
  const success = operation.responses['200'] ?? operation.responses['201'];
  const json = success.content?.['application/json']?.schema;
  const watches = success.content?.['text/event-stream'] !== undefined;
  const out = [];

  if (json) {
    const headers = all.filter((p) => p.in === 'header' && !AUTOMATIC.includes(p.name));
    const requestQuery = watches ? query.filter((p) => !WATCH_ONLY.includes(p.name)) : query;
    const optional = [...requestQuery, ...headers];
    const args = [...pathArgs];
    const bodies = Object.entries(operation.requestBody?.content ?? {});
    let contentType;
    if (bodies.length > 0) {
      const [mediaType, content] = bodies[0];
      args.push(`body: ${type(content.schema, used)}`);
      if (mediaType !== 'application/json') contentType = mediaType;
    }
    args.push(options(optional, used));
    const settings = [];
    if (bodies.length > 0) settings.push('body');
    if (requestQuery.length > 0) settings.push(`params: queryParams(${record(requestQuery)})`);
    if (headers.length > 0 || contentType) {
      const extra = contentType ? [`'Content-Type': '${contentType}'`] : [];
      const values = [...headers.map((p) => `${key(p.name)}: options.${camel(p.name)}`), ...extra];
      settings.push(`headers: headerValues({ ${values.join(', ')} })`);
    }
    const result = type(json, used);
    const request = settings.length > 0 ? `, { ${settings.join(', ')} }` : '';
    out.push(
      `  /** ${operation.summary}. */\n` +
        `  ${operation.operationId}(${args.filter(Boolean).join(', ')}): Observable<${result}> {\n` +
        `    return this.http.request<${result}>('${method.toUpperCase()}', ${url}${request});\n` +
        '  }\n',
    );
  }

  if (watches) {
    const isList = query.some((p) => p.name === 'watch');
    const watchQuery = query.filter((p) => !['watch', 'sort', 'limit', 'continue'].includes(p.name));
    const required = watchQuery.filter((p) => p.required);
    const optional = watchQuery.filter((p) => !p.required);
    const args = [
      ...pathArgs,
      ...required.map((p) => `${camel(p.name)}: ${type(p.schema, used)}`),
      options(optional, used),
    ];
    const values = [
      ...(isList ? ['watch: true'] : []),
      ...required.map((p) => `${key(p.name)}: ${camel(p.name)}`),
      ...optional.map((p) => `${key(p.name)}: options.${camel(p.name)}`),
    ];
    // Operation ids are unique, so these names are too: listTypesWatchUrl is not watchTypesUrl.
    const name = isList ? `${operation.operationId}WatchUrl` : `${operation.operationId}Url`;
    out.push(
      `  /** URL for an EventSource: ${operation.summary.toLowerCase()}. */\n` +
        `  ${name}(${args.filter(Boolean).join(', ')}): string {\n` +
        `    return withQuery(${url}, { ${values.join(', ')} });\n` +
        '  }\n',
    );
  }
  return out;
}

function service() {
  const used = new Set();
  const all = [];
  for (const [path, item] of Object.entries(document.paths)) {
    for (const method of METHODS.filter((m) => item[m])) {
      all.push(...methods(path, method, item[method], item.parameters ?? [], used));
    }
  }
  const base = document.servers[0].url;
  return `${HEADER}
import { HttpClient, HttpParams } from '@angular/common/http';
import { Injectable, InjectionToken, inject } from '@angular/core';
import { Observable } from 'rxjs';
import type {
${[...used].sort().map((name) => `  ${name},\n`).join('')}} from './models';

/** Where the API is served; override it to talk to another origin. */
export const API_BASE = new InjectionToken<string>('API_BASE', {
  providedIn: 'root',
  factory: () => '${base}',
});

type Value = string | number | boolean | readonly string[] | undefined;

/** The set values, arrays comma-separated. */
function present(values: Record<string, Value>): [string, string][] {
  return Object.entries(values)
    .filter(([, value]) => value !== undefined)
    .map(([name, value]) => [name, String(value)]);
}

function queryParams(values: Record<string, Value>): HttpParams {
  return present(values).reduce((params, [name, value]) => params.set(name, value), new HttpParams());
}

function headerValues(values: Record<string, Value>): Record<string, string> {
  return Object.fromEntries(present(values));
}

function withQuery(url: string, values: Record<string, Value>): string {
  const query = new URLSearchParams(present(values)).toString();
  return query ? \`\${url}?\${query}\` : url;
}

/** One method per operation of the API, and a URL per watch. */
@Injectable({ providedIn: 'root' })
export class ApiService {
  private readonly http = inject(HttpClient);
  private readonly base = inject(API_BASE);

${all.join('\n')}}
`;
}

const files = {
  'models.ts': models(),
  'api.service.ts': service(),
  'index.ts': `${HEADER}\nexport * from './api.service';\nexport * from './models';\n`,
};

const existing = existsSync(target) ? readdirSync(target) : [];
if (process.argv.includes('--check')) {
  const stale = [
    ...Object.keys(files).filter(
      (name) => !existing.includes(name) || readFileSync(join(target, name), 'utf8') !== files[name],
    ),
    ...existing.filter((name) => !(name in files)),
  ];
  if (stale.length > 0) {
    console.error(`src/app/api is stale (${stale.join(', ')}): run \`make codegen\` and commit the result`);
    process.exit(1);
  }
} else {
  mkdirSync(target, { recursive: true });
  for (const name of existing.filter((name) => !(name in files))) rmSync(join(target, name), { recursive: true });
  for (const [name, content] of Object.entries(files)) writeFileSync(join(target, name), content);
}
