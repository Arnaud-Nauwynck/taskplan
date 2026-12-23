import * as dagre from 'dagre';

/** A node of GET /plans/{plan}/graph (see TaskGraph on the server). */
export interface GraphNode {
  id: string;
  plan: string;
  title?: string;
  status?: string;
  priority?: number;
  kind?: string;
  ready: boolean;
  /** The live claim of the task, or null when nobody holds it. */
  claimed: { holder?: unknown; expireTime?: string | null } | null;
}

/** An edge goes from the blocker (or the parent) to the task that depends on it (or the child). */
export interface GraphEdge {
  from: string;
  to: string;
  kind: 'blocks' | 'parent' | 'relates';
}

export interface GraphResponse {
  plan: string;
  root: string | null;
  nodes: GraphNode[];
  edges: GraphEdge[];
  /** True when the server stopped at its node cap, so some tasks are missing. */
  truncated: boolean;
}

/** How a node is coloured. Closed wins over the other states; claimed wins over ready. */
export type NodeState = 'closed' | 'claimed' | 'ready' | 'open';

export const NODE_STATES: readonly NodeState[] = ['ready', 'claimed', 'open', 'closed'];

export const NODE_STATE_LABELS: Record<NodeState, string> = {
  ready: 'Ready',
  claimed: 'Claimed',
  open: 'Open (blocked or not ready)',
  closed: 'Closed (completed or canceled)',
};

/** up follows blockers and parents, down follows dependants and children, both follows all of them. */
export type Direction = 'up' | 'down' | 'both';

export const DEPTH_CHOICES =['1', '2', '3', '4', '5', 'all'] as const;

/** Node box size in layout units; the view scales the whole layout with zoom. */
export const NODE_WIDTH = 200;
export const NODE_HEIGHT = 56;

export interface PositionedNode {
  node: GraphNode;
  x: number;
  y: number;
  state: NodeState;
}

export interface PositionedEdge {
  edge: GraphEdge;
  /** SVG path data for the edge, from the blocker or parent to the dependant or child. */
  path: string;
}

export interface Layout {
  width: number;
  height: number;
  nodes: PositionedNode[];
  edges: PositionedEdge[];
}

/** Reads the response of the graph endpoint, failing loudly on a shape it does not know. */
export function parseGraph(raw: unknown): GraphResponse {
  if (typeof raw !== 'object' || raw === null) {
    throw new Error('The graph response is not an object');
  }
  const body = raw as Partial<GraphResponse>;
  if (!Array.isArray(body.nodes) || !Array.isArray(body.edges)) {
    throw new Error('The graph response has no nodes or edges');
  }
  return {
    plan: body.plan ?? '',
    root: body.root ?? null,
    nodes: body.nodes,
    edges: body.edges,
    truncated: body.truncated === true,
  };
}

export function nodeState(node: GraphNode): NodeState {
  if (node.status === 'completed' || node.status === 'canceled') {
    return 'closed';
  }
  if (node.claimed !== null && node.claimed !== undefined) {
    return 'claimed';
  }
  return node.ready ? 'ready' : 'open';
}

function edgeKey(edge: GraphEdge): string {
  return `${edge.kind}:${edge.from}>${edge.to}`;
}

/**
 * Union of two graph responses, used when a subtree is expanded: nodes and edges are keyed by id, the newer copy wins.
 * The root and plan stay those of the base; the result is truncated when either side was.
 */
export function mergeGraphs(base: GraphResponse, extra: GraphResponse): GraphResponse {
  const nodes = new Map<string, GraphNode>();
  for (const node of base.nodes) {
    nodes.set(node.id, node);
  }
  for (const node of extra.nodes) {
    nodes.set(node.id, node);
  }
  const edges = new Map<string, GraphEdge>();
  for (const edge of [...base.edges, ...extra.edges]) {
    edges.set(edgeKey(edge), edge);
  }
  return {
    plan: base.plan,
    root: base.root,
    nodes: [...nodes.values()],
    edges: [...edges.values()],
    truncated: base.truncated || extra.truncated,
  };
}

/** SVG path through the points of a dagre edge: a straight move to the first point, then lines through the rest. */
export function edgePath(points: readonly { x: number; y: number }[]): string {
  return points.map((point, index) => `${index === 0 ? 'M' : 'L'}${point.x} ${point.y}`).join(' ');
}

/**
 * Lays the graph out left to right with dagre (blockers on the left, dependants on the right). Edges whose ends are
 * not both in the graph are skipped, so a partial graph still lays out.
 */
export function layoutGraph(graph: GraphResponse): Layout {
  const dag = new dagre.graphlib.Graph({ multigraph: true });
  dag.setGraph({ rankdir: 'LR', nodesep: 24, ranksep: 64, marginx: 16, marginy: 16 });
  dag.setDefaultEdgeLabel(() => ({}));

  const known = new Set<string>();
  for (const node of graph.nodes) {
    if (!known.has(node.id)) {
      known.add(node.id);
      dag.setNode(node.id, { width: NODE_WIDTH, height: NODE_HEIGHT });
    }
  }
  const drawn: GraphEdge[] = [];
  for (const edge of graph.edges) {
    if (known.has(edge.from) && known.has(edge.to) && edge.from !== edge.to) {
      dag.setEdge({ v: edge.from, w: edge.to, name: edgeKey(edge) }, {});
      drawn.push(edge);
    }
  }
  dagre.layout(dag);

  const nodes: PositionedNode[] = graph.nodes
    .filter((node, index, all) => all.findIndex((other) => other.id === node.id) === index)
    .map((node) => {
      const placed = dag.node(node.id);
      return {
        node,
        // dagre reports centres; the view draws from the top-left corner.
        x: placed.x - NODE_WIDTH / 2,
        y: placed.y - NODE_HEIGHT / 2,
        state: nodeState(node),
      };
    });
  const edges: PositionedEdge[] = drawn.map((edge) => {
    const placed = dag.edge({ v: edge.from, w: edge.to, name: edgeKey(edge) });
    return { edge, path: edgePath(placed.points) };
  });

  const size = dag.graph();
  return { width: size.width ?? 0, height: size.height ?? 0, nodes, edges };
}

/** Human label of a node for the detail panel and the SVG title: its id, then its title when it has one. */
export function nodeLabel(node: GraphNode): string {
  return node.title ? `${node.id} · ${node.title}` : node.id;
}
