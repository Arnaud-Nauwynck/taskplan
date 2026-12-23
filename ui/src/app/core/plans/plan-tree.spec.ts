import { flattenPlanTree, parentPlan } from './plan-tree';

describe('plan tree', () => {
  it('finds the parent of a dotted plan, root for top-level plans', () => {
    expect(parentPlan('a.b.c')).toBe('a.b');
    expect(parentPlan('a')).toBe('root');
    expect(parentPlan('root')).toBeNull();
  });

  it('lists root first, then children depth first, siblings by name', () => {
    const tree = flattenPlanTree(['z', 'a.b', 'a', 'a.a', 'a.b.c']);
    expect(tree.map((node) => [node.id, node.depth])).toEqual([
      ['root', 0],
      ['a', 1],
      ['a.a', 2],
      ['a.b', 2],
      ['a.b.c', 3],
      ['z', 1],
    ]);
    expect(tree.find((node) => node.id === 'a.b.c')?.name).toBe('c');
  });

  it('attaches a plan whose parent is not known under root', () => {
    const tree = flattenPlanTree(['x.y']);
    expect(tree.map((node) => [node.id, node.depth])).toEqual([
      ['root', 0],
      ['x.y', 1],
    ]);
  });

  it('keeps root once even when it is listed', () => {
    expect(flattenPlanTree(['root', 'a']).map((node) => node.id)).toEqual(['root', 'a']);
  });
});
