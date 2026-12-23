import type { GraphEdge, GraphNode, GraphResponse } from './dag.model';
import { NODE_HEIGHT, NODE_WIDTH, edgePath, layoutGraph, mergeGraphs, nodeState, parseGraph } from './dag.model';

function node(id: string, patch: Partial<GraphNode> = {}): GraphNode {
  return { id, plan: 'root', title: `Title ${id}`, status: 'unstarted', ready: false, claimed: null, ...patch };
}

function graph(nodes: GraphNode[], edges: GraphEdge[] = [], truncated = false): GraphResponse {
  return { plan: 'root', root: null, nodes, edges, truncated };
}

describe('dag model', () => {
  it('colours closed tasks closed whatever their claim, then claimed, ready and open', () => {
    expect(nodeState(node('a', { status: 'completed', ready: true }))).toBe('closed');
    expect(nodeState(node('b', { status: 'canceled', claimed: { holder: 'x' } }))).toBe('closed');
    expect(nodeState(node('c', { ready: true, claimed: { holder: 'x', expireTime: null } }))).toBe('claimed');
    expect(nodeState(node('d', { ready: true }))).toBe('ready');
    expect(nodeState(node('e', { ready: false }))).toBe('open');
  });

  it('parses the graph response and rejects a body without nodes or edges', () => {
    const parsed = parseGraph({ plan: 'root', root: 'a', nodes: [node('a')], edges: [], truncated: true });
    expect(parsed.root).toBe('a');
    expect(parsed.truncated).toBe(true);
    expect(() => parseGraph({ plan: 'root' })).toThrow();
    expect(() => parseGraph(null)).toThrow();
  });

  it('merges expanded subtrees by id, keeping the base root and the truncated flag', () => {
    const base = graph([node('a'), node('b', { title: 'old' })], [{ from: 'a', to: 'b', kind: 'blocks' }]);
    const extra = graph(
      [node('b', { title: 'new' }), node('c')],
      [
        { from: 'a', to: 'b', kind: 'blocks' },
        { from: 'b', to: 'c', kind: 'parent' },
      ],
      true,
    );
    const merged = mergeGraphs(base, extra);
    expect(merged.nodes.map((n) => n.id).sort()).toEqual(['a', 'b', 'c']);
    expect(merged.nodes.find((n) => n.id === 'b')?.title).toBe('new');
    expect(merged.edges).toHaveLength(2);
    expect(merged.truncated).toBe(true);
  });

  it('lays nodes out left to right with blockers before dependants', () => {
    const layout = layoutGraph(
      graph(
        [node('a'), node('b'), node('c')],
        [
          { from: 'a', to: 'b', kind: 'blocks' },
          { from: 'b', to: 'c', kind: 'blocks' },
        ],
      ),
    );
    const x = (id: string) => layout.nodes.find((placed) => placed.node.id === id)?.x ?? NaN;
    expect(x('a')).toBeLessThan(x('b'));
    expect(x('b')).toBeLessThan(x('c'));
    expect(layout.width).toBeGreaterThan(0);
    expect(layout.height).toBeGreaterThan(0);
    expect(layout.edges).toHaveLength(2);
    expect(layout.edges[0].path.startsWith('M')).toBe(true);
  });

  it('skips edges whose ends are not in the graph and a self loop, without failing', () => {
    const layout = layoutGraph(
      graph([node('a'), node('b')], [
        { from: 'a', to: 'missing', kind: 'blocks' },
        { from: 'a', to: 'a', kind: 'parent' },
        { from: 'a', to: 'b', kind: 'parent' },
      ]),
    );
    expect(layout.edges.map((item) => item.edge.to)).toEqual(['b']);
  });

  it('centres positions on the box size so the view draws from the top-left corner', () => {
    const layout = layoutGraph(graph([node('a')]));
    expect(layout.nodes[0].x).toBeGreaterThanOrEqual(0);
    expect(layout.nodes[0].y).toBeGreaterThanOrEqual(0);
    expect(NODE_WIDTH).toBeGreaterThan(0);
    expect(NODE_HEIGHT).toBeGreaterThan(0);
  });

  it('builds SVG path data through the points of an edge', () => {
    expect(edgePath([{ x: 1, y: 2 }, { x: 3, y: 4 }])).toBe('M1 2 L3 4');
  });

  it('lays out a 300-node fixture', () => {
    const nodes = Array.from({ length: 300 }, (_, i) => node(`t${i}`));
    const edges: GraphEdge[] = nodes.slice(1).map((n, i) => ({ from: nodes[i].id, to: n.id, kind: 'blocks' }));
    const layout = layoutGraph(graph(nodes, edges));
    expect(layout.nodes).toHaveLength(300);
    expect(layout.edges).toHaveLength(299);
  });
});
