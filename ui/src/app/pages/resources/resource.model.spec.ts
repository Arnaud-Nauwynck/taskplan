import { canVerb, formatCell, jsonPathValue, mergePatchOf, parseBody, parsePrinterColumns, validateAgainstSchema } from './resource.model';

describe('parsePrinterColumns', () => {
  it('keeps well-formed columns and skips the rest', () => {
    const columns = parsePrinterColumns([
      { name: 'ID', jsonPath: '$.id', type: 'string' },
      { name: 'BAD', jsonPath: '$.x', type: 'color' },
      { name: 'NO PATH', type: 'string' },
      'nonsense',
      null,
      { name: 'EXPIRES', jsonPath: '$.expireTime', type: 'date' },
    ]);
    expect(columns).toEqual([
      { name: 'ID', jsonPath: '$.id', type: 'string' },
      { name: 'EXPIRES', jsonPath: '$.expireTime', type: 'date' },
    ]);
  });

  it('answers no columns when the field is absent or not a list', () => {
    expect(parsePrinterColumns(undefined)).toEqual([]);
    expect(parsePrinterColumns({ name: 'ID' })).toEqual([]);
  });
});

describe('jsonPathValue', () => {
  const resource = { id: 'a', labels: { owner: 'me' }, blockedBy: ['x', 'y'], nested: { deep: { value: 3 } } };

  it('reads top-level and nested fields', () => {
    expect(jsonPathValue(resource, '$.id')).toBe('a');
    expect(jsonPathValue(resource, '$.labels.owner')).toBe('me');
    expect(jsonPathValue(resource, '$.nested.deep.value')).toBe(3);
  });

  it('reads list elements by index', () => {
    expect(jsonPathValue(resource, '$.blockedBy[1]')).toBe('y');
  });

  it('answers undefined for missing steps and unsupported paths', () => {
    expect(jsonPathValue(resource, '$.missing.deeper')).toBeUndefined();
    expect(jsonPathValue(resource, '$.id.length')).toBeUndefined();
    expect(jsonPathValue(resource, 'id')).toBeUndefined();
    expect(jsonPathValue(resource, '$.blockedBy[9]')).toBeUndefined();
  });

  it('answers the whole document for $', () => {
    expect(jsonPathValue(resource, '$')).toBe(resource);
  });
});

describe('formatCell', () => {
  it('shortens dates to minutes and leaves unparseable dates as they are', () => {
    expect(formatCell('2026-12-19T10:20:30Z', 'date')).toBe('2026-12-19 10:20');
    expect(formatCell('soon', 'date')).toBe('soon');
  });

  it('shows missing values as empty and objects as JSON', () => {
    expect(formatCell(undefined, 'string')).toBe('');
    expect(formatCell(null, 'integer')).toBe('');
    expect(formatCell({ a: 1 }, 'string')).toBe('{"a":1}');
    expect(formatCell(true, 'boolean')).toBe('true');
    expect(formatCell(4, 'integer')).toBe('4');
  });
});

describe('canVerb', () => {
  it('matches the type and verb, with * as a wildcard on either', () => {
    const rules = [
      { types: ['task'], verbs: ['get', 'list'] },
      { types: ['*'], verbs: ['patch'] },
    ];
    expect(canVerb(rules, 'list', 'task')).toBe(true);
    expect(canVerb(rules, 'create', 'task')).toBe(false);
    expect(canVerb(rules, 'patch', 'lease')).toBe(true);
    expect(canVerb([{ types: ['*'], verbs: ['*'] }], 'delete', 'anything')).toBe(true);
    expect(canVerb([], 'get', 'task')).toBe(false);
  });
});

describe('parseBody', () => {
  it('accepts a JSON object', () => {
    expect(parseBody('{"id":"a"}')).toEqual({ value: { id: 'a' } });
  });

  it('rejects text that is not JSON and JSON that is not an object', () => {
    expect(parseBody('{id')).toEqual({ error: expect.stringContaining('not valid JSON') });
    expect(parseBody('[1]')).toEqual({ error: 'the body must be a JSON object' });
    expect(parseBody('"x"')).toEqual({ error: 'the body must be a JSON object' });
  });
});

describe('mergePatchOf', () => {
  it('answers null when nothing changed', () => {
    expect(mergePatchOf({ a: 1, labels: { x: 'y' } }, { a: 1, labels: { x: 'y' } })).toBeNull();
  });

  it('sends changed and added fields, and null for removed ones', () => {
    expect(mergePatchOf({ a: 1, b: 2 }, { a: 5, c: 'new' })).toEqual({ a: 5, b: null, c: 'new' });
  });

  it('recurses into objects so that untouched siblings are not sent', () => {
    expect(mergePatchOf({ labels: { x: '1', y: '2' } }, { labels: { x: '1', y: '3' } })).toEqual({ labels: { y: '3' } });
    expect(mergePatchOf({ labels: { x: '1' } }, { labels: {} })).toEqual({ labels: { x: null } });
  });

  it('replaces arrays and values of another kind whole', () => {
    expect(mergePatchOf({ list: [1, 2] }, { list: [1] })).toEqual({ list: [1] });
    expect(mergePatchOf({ v: { a: 1 } }, { v: 'text' })).toEqual({ v: 'text' });
  });
});

describe('validateAgainstSchema', () => {
  const schema = {
    type: 'object',
    required: ['resourceType'],
    properties: {
      resourceType: { enum: ['task', 'workspace'] },
      priority: { type: 'integer' },
      title: { type: 'string', minLength: 2, maxLength: 5 },
      tags: { type: 'array', items: { type: 'string' } },
    },
  };

  it('accepts a body that matches', () => {
    expect(validateAgainstSchema(schema, { resourceType: 'task', priority: 2, title: 'ok', tags: ['a'] })).toEqual([]);
  });

  it('reports missing required fields, wrong types, enum and length violations', () => {
    expect(validateAgainstSchema(schema, { priority: 1.5 })).toEqual([
      '$.resourceType: is required',
      '$.priority: must be integer',
    ]);
    expect(validateAgainstSchema(schema, { resourceType: 'other' })).toEqual([
      '$.resourceType: must be one of ["task","workspace"]',
    ]);
    expect(validateAgainstSchema(schema, { resourceType: 'task', title: 'x' })).toEqual([
      '$.title: must be at least 2 characters',
    ]);
    expect(validateAgainstSchema(schema, { resourceType: 'task', tags: [1] })).toEqual(['$.tags[0]: must be string']);
  });

  it('checks nothing when there is no schema or it is a reference the client cannot resolve', () => {
    expect(validateAgainstSchema(undefined, { anything: true })).toEqual([]);
    expect(validateAgainstSchema({ $ref: 'urn:taskplan:schema:task' }, {})).toEqual([]);
  });
});
