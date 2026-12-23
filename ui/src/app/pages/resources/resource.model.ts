import type { MergePatch } from '../../api';

/** The printer column types the type registry accepts. */
export type PrinterColumnType = 'string' | 'integer' | 'number' | 'boolean' | 'date';

/** One column of a registered type's grid, as declared in its `printerColumns`. */
export interface PrinterColumn {
  name: string;
  jsonPath: string;
  type: PrinterColumnType;
}

/** A JSON Schema document; kept loose, the validator below reads the keywords it knows. */
export type Schema = Record<string, unknown>;

/** The fields of a `type` resource that the generic views use. */
export interface TypeDefinition {
  id: string;
  scope: string;
  idStrategy: string;
  printerColumns: PrinterColumn[];
  schema?: Schema;
}

/** One `{types, verbs}` rule of a principal, as `whoami` reports it. */
export interface Rule {
  types: string[];
  verbs: string[];
}

/** Fields the server owns; the detail editor shows the rest, which is the writable body. */
export const SYSTEM_FIELDS = ['type', 'plan', 'id', 'version', 'createdTime', 'updatedTime', 'createdBy', 'updatedBy'];

const PRINTER_TYPES: readonly string[] = ['string', 'integer', 'number', 'boolean', 'date'];

/** Reads the printer columns of a `type` resource, skipping any entry that is not well formed. */
export function parsePrinterColumns(value: unknown): PrinterColumn[] {
  if (!Array.isArray(value)) {
    return [];
  }
  const columns: PrinterColumn[] = [];
  for (const entry of value) {
    if (entry === null || typeof entry !== 'object') {
      continue;
    }
    const { name, jsonPath, type } = entry as Record<string, unknown>;
    if (typeof name === 'string' && typeof jsonPath === 'string' && typeof type === 'string' && PRINTER_TYPES.includes(type)) {
      columns.push({ name, jsonPath, type: type as PrinterColumnType });
    }
  }
  return columns;
}

/** Reads the fields of a `type` resource that the generic views need. */
export function typeDefinitionOf(resource: Record<string, unknown>): TypeDefinition {
  const schema = resource['schema'];
  return {
    id: String(resource['id'] ?? ''),
    scope: typeof resource['scope'] === 'string' ? resource['scope'] : 'plan',
    idStrategy: typeof resource['idStrategy'] === 'string' ? resource['idStrategy'] : 'name',
    printerColumns: parsePrinterColumns(resource['printerColumns']),
    schema: schema !== null && typeof schema === 'object' && !Array.isArray(schema) ? (schema as Schema) : undefined,
  };
}

/**
 * Evaluates a printer column's jsonPath against a resource: `$`, then dotted names and `[n]` indexes, e.g.
 * `$.expireTime` or `$.labels.owner` or `$.blockedBy[0]`. Anything else, or a missing step, is undefined.
 */
export function jsonPathValue(root: unknown, path: string): unknown {
  if (!path.startsWith('$')) {
    return undefined;
  }
  const step = /\.([^.[\]]+)|\[(\d+)\]/y;
  const rest = path.slice(1);
  let current: unknown = root;
  let position = 0;
  while (position < rest.length) {
    step.lastIndex = position;
    const match = step.exec(rest);
    if (match === null || current === null || typeof current !== 'object') {
      return undefined;
    }
    position = step.lastIndex;
    const key: string | number = match[1] !== undefined ? match[1] : Number(match[2]);
    current = (current as Record<string | number, unknown>)[key];
  }
  return current;
}

/** The text of a cell: dates shortened to minute precision, objects as compact JSON, missing values empty. */
export function formatCell(value: unknown, type: PrinterColumnType): string {
  if (value === undefined || value === null) {
    return '';
  }
  if (type === 'date') {
    const text = String(value);
    return Number.isNaN(Date.parse(text)) ? text : text.slice(0, 16).replace('T', ' ');
  }
  if (typeof value === 'object') {
    return JSON.stringify(value);
  }
  return String(value);
}

/** Whether some rule grants the verb on the type. The server checks again on every write; this only shapes the UI. */
export function canVerb(rules: readonly Rule[], verb: string, type: string): boolean {
  return rules.some(
    (rule) => (rule.types.includes('*') || rule.types.includes(type)) && (rule.verbs.includes('*') || rule.verbs.includes(verb)),
  );
}

/** Parses the editor text as one JSON object; the error says why it is not one. */
export function parseBody(text: string): { value: Record<string, unknown> } | { error: string } {
  let value: unknown;
  try {
    value = JSON.parse(text);
  } catch (error) {
    return { error: `not valid JSON: ${(error as Error).message}` };
  }
  if (!isObject(value)) {
    return { error: 'the body must be a JSON object' };
  }
  return { value };
}

/** The body fields of a resource: everything the editor may change. */
export function bodyOf(resource: Record<string, unknown>): Record<string, unknown> {
  return Object.fromEntries(Object.entries(resource).filter(([key]) => !SYSTEM_FIELDS.includes(key)));
}

/**
 * The JSON merge patch (RFC 7386) that turns `before` into `after`: changed fields carry their new value, removed
 * fields are null, unchanged fields are left out. Returns null when nothing changed.
 */
export function mergePatchOf(before: Record<string, unknown>, after: Record<string, unknown>): MergePatch | null {
  const patch: Record<string, unknown> = {};
  for (const key of Object.keys(before)) {
    if (!(key in after)) {
      patch[key] = null;
    }
  }
  for (const [key, value] of Object.entries(after)) {
    const old = before[key];
    if (!(key in before)) {
      patch[key] = value;
    } else if (isObject(old) && isObject(value)) {
      const nested = mergePatchOf(old, value);
      if (nested !== null) {
        patch[key] = nested;
      }
    } else if (!sameJson(old, value)) {
      patch[key] = value;
    }
  }
  return Object.keys(patch).length === 0 ? null : (patch as MergePatch);
}

/**
 * Checks a value against the keywords of a JSON Schema the generic views can read: type, enum, required, properties,
 * items, minLength and maxLength. Other keywords, and `$ref` (which needs a schema registry), are not checked here;
 * the server validates every write and its answer is shown when it refuses.
 */
export function validateAgainstSchema(schema: Schema | undefined, value: unknown, path = '$'): string[] {
  if (schema === undefined || typeof schema !== 'object' || '$ref' in schema) {
    return [];
  }
  const errors: string[] = [];
  const types = schema['type'];
  if (types !== undefined) {
    const allowed = Array.isArray(types) ? (types as string[]) : [String(types)];
    if (!allowed.some((type) => hasJsonType(value, type))) {
      return [`${path}: must be ${allowed.join(' or ')}`];
    }
  }
  if (Array.isArray(schema['enum']) && !(schema['enum'] as unknown[]).some((option) => sameJson(option, value))) {
    errors.push(`${path}: must be one of ${JSON.stringify(schema['enum'])}`);
  }
  if (typeof value === 'string') {
    if (typeof schema['minLength'] === 'number' && value.length < schema['minLength']) {
      errors.push(`${path}: must be at least ${schema['minLength']} characters`);
    }
    if (typeof schema['maxLength'] === 'number' && value.length > schema['maxLength']) {
      errors.push(`${path}: must be at most ${schema['maxLength']} characters`);
    }
  }
  if (isObject(value)) {
    const required = Array.isArray(schema['required']) ? (schema['required'] as string[]) : [];
    for (const name of required) {
      if (value[name] === undefined) {
        errors.push(`${path}.${name}: is required`);
      }
    }
    const properties = isObject(schema['properties']) ? (schema['properties'] as Record<string, Schema>) : {};
    for (const [name, sub] of Object.entries(properties)) {
      if (value[name] !== undefined) {
        errors.push(...validateAgainstSchema(sub, value[name], `${path}.${name}`));
      }
    }
  }
  if (Array.isArray(value) && isObject(schema['items'])) {
    value.forEach((item, index) => errors.push(...validateAgainstSchema(schema['items'] as Schema, item, `${path}[${index}]`)));
  }
  return errors;
}

function hasJsonType(value: unknown, type: string): boolean {
  switch (type) {
    case 'object':
      return isObject(value);
    case 'array':
      return Array.isArray(value);
    case 'string':
      return typeof value === 'string';
    case 'integer':
      return typeof value === 'number' && Number.isInteger(value);
    case 'number':
      return typeof value === 'number';
    case 'boolean':
      return typeof value === 'boolean';
    case 'null':
      return value === null;
    default:
      return true;
  }
}

function isObject(value: unknown): value is Record<string, unknown> {
  return value !== null && typeof value === 'object' && !Array.isArray(value);
}

function sameJson(a: unknown, b: unknown): boolean {
  return JSON.stringify(a) === JSON.stringify(b);
}
