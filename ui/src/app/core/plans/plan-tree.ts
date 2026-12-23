/** A plan in the selector tree: its dotted id, its name (last segment) and how deep it sits below root. */
export interface PlanNode {
  id: string;
  name: string;
  depth: number;
}

export const ROOT_PLAN = 'root';

/** The parent of a plan: root for top-level plans, else the dotted prefix. Root has no parent. */
export function parentPlan(plan: string): string | null {
  if (plan === ROOT_PLAN) {
    return null;
  }
  const cut = plan.lastIndexOf('.');
  return cut < 0 ? ROOT_PLAN : plan.substring(0, cut);
}

/**
 * Orders plans as a tree, depth first, siblings by name. Root is always first. A plan whose parent is not in the list
 * is attached under root, so a missing ancestor never hides a plan.
 */
export function flattenPlanTree(plans: readonly string[]): PlanNode[] {
  const ids = new Set(plans);
  ids.add(ROOT_PLAN);
  const children = new Map<string, string[]>();
  for (const id of ids) {
    if (id === ROOT_PLAN) {
      continue;
    }
    const parent = parentPlan(id) ?? ROOT_PLAN;
    const attachTo = ids.has(parent) ? parent : ROOT_PLAN;
    children.set(attachTo, [...(children.get(attachTo) ?? []), id]);
  }

  const nodes: PlanNode[] = [];
  const visit = (id: string, depth: number) => {
    nodes.push({ id, name: id === ROOT_PLAN ? ROOT_PLAN : id.substring(id.lastIndexOf('.') + 1), depth });
    for (const child of (children.get(id) ?? []).sort((a, b) => a.localeCompare(b))) {
      visit(child, depth + 1);
    }
  };
  visit(ROOT_PLAN, 0);
  return nodes;
}
