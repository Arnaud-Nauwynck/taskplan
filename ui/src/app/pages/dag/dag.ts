import { ChangeDetectionStrategy, Component, DestroyRef, computed, effect, inject, input, signal, untracked } from '@angular/core';
import { takeUntilDestroyed } from '@angular/core/rxjs-interop';
import { Router } from '@angular/router';
import { ApiService } from '../../api';
import { taskHref } from '../task-detail/markdown';
import {
  DEPTH_CHOICES,
  Direction,
  GraphNode,
  GraphResponse,
  NODE_HEIGHT,
  NODE_STATE_LABELS,
  NODE_STATES,
  NODE_WIDTH,
  layoutGraph,
  mergeGraphs,
  nodeLabel,
  parseGraph,
} from './dag.model';

/** The view transform: translation in pixels and a zoom factor. */
interface View {
  x: number;
  y: number;
  zoom: number;
}

const MIN_ZOOM = 0.2;
const MAX_ZOOM = 3;
const HOME_VIEW: View = { x: 16, y: 16, zoom: 1 };

/**
 * DAG view of one plan: the blocking and parent/child graph from GET /plans/{plan}/graph, laid out with dagre and drawn
 * as SVG. The user picks a root task and a depth (or the whole plan) and pans and zooms. A click opens the task;
 * a double click (or Enter on a focused node) expands the node, loading its direct dependants and children on demand.
 */
@Component({
  selector: 'tp-dag',
  templateUrl: './dag.html',
  styleUrl: './dag.css',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Dag {
  private readonly api = inject(ApiService);
  private readonly router = inject(Router);
  private readonly destroyRef = inject(DestroyRef);

  /** The plan whose graph is shown; bound from the route. */
  readonly plan = input.required<string>();

  readonly states = NODE_STATES;
  readonly stateLabels = NODE_STATE_LABELS;
  readonly depthChoices = DEPTH_CHOICES;
  readonly nodeWidth = NODE_WIDTH;
  readonly nodeHeight = NODE_HEIGHT;
  readonly nodeLabel = nodeLabel;

  /** Form state: the root task id (blank for the whole plan), the depth, the direction and closed tasks. */
  readonly rootInput = signal('');
  readonly depthInput = signal<(typeof DEPTH_CHOICES)[number]>('2');
  readonly directionInput = signal<Direction>('both');
  readonly includeClosed = signal(false);

  readonly status = signal<'idle' | 'loading' | 'ready' | 'error'>('idle');
  readonly errorMessage = signal<string | null>(null);
  readonly graph = signal<GraphResponse | null>(null);
  readonly expanding = signal<string | null>(null);

  readonly layout = computed(() => {
    const current = this.graph();
    return current === null ? null : layoutGraph(current);
  });

  readonly view = signal<View>(HOME_VIEW);
  private drag: { pointerId: number; startX: number; startY: number; originX: number; originY: number } | null = null;

  /** Ignores responses of requests that were superseded by a newer load. */
  private requestSeq = 0;

  constructor() {
    // Reload when the route's plan changes; the component instance is reused across plans.
    effect(() => {
      const plan = this.plan();
      untracked(() => {
        this.graph.set(null);
        this.load(plan);
      });
    });
  }

  /** Applies the form: loads the graph from the root (or the whole plan) at the chosen depth. */
  apply(): void {
    this.load(this.plan());
  }

  depthLabel(choice: string): string {
    return choice === 'all' ? 'all levels' : `${choice} level${choice === '1' ? '' : 's'}`;
  }

  setRoot(value: string): void {
    this.rootInput.set(value.trim());
  }

  setDepth(value: string): void {
    this.depthInput.set((DEPTH_CHOICES as readonly string[]).includes(value) ? (value as (typeof DEPTH_CHOICES)[number]) : '2');
  }

  setDirection(value: string): void {
    this.directionInput.set(value === 'up' || value === 'down' ? value : 'both');
  }

  setIncludeClosed(checked: boolean): void {
    this.includeClosed.set(checked);
  }

  /** A plain click opens the task's detail page. */
  open(node: GraphNode): void {
    void this.router.navigateByUrl(taskHref(this.plan(), node.id));
  }

  /** Loads the direct dependants and children of a node and merges them into the graph already on screen. */
  expand(node: GraphNode): void {
    const base = this.graph();
    if (base === null || this.expanding() !== null) {
      return;
    }
    this.expanding.set(node.id);
    this.api
      .getGraph(this.plan(), { root: node.id, depth: '1', direction: 'down', include: this.includeClosed() ? 'closed' : undefined })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (raw) => {
          this.graph.set(mergeGraphs(base, parseGraph(raw)));
          this.expanding.set(null);
        },
        error: () => {
          this.expanding.set(null);
          this.errorMessage.set(`Could not expand ${node.id}`);
        },
      });
  }

  onNodeKey(event: KeyboardEvent, node: GraphNode): void {
    if (event.key === 'Enter') {
      event.preventDefault();
      this.expand(node);
    }
  }

  zoomIn(): void {
    this.zoomBy(1.25);
  }

  zoomOut(): void {
    this.zoomBy(1 / 1.25);
  }

  resetView(): void {
    this.view.set(HOME_VIEW);
  }

  onWheel(event: WheelEvent, host: HTMLElement): void {
    event.preventDefault();
    const rect = host.getBoundingClientRect();
    this.zoomBy(event.deltaY < 0 ? 1.1 : 1 / 1.1, event.clientX - rect.left, event.clientY - rect.top);
  }

  onPointerDown(event: PointerEvent, host: HTMLElement): void {
    if (event.button !== 0) {
      return;
    }
    host.setPointerCapture(event.pointerId);
    const current = this.view();
    this.drag = { pointerId: event.pointerId, startX: event.clientX, startY: event.clientY, originX: current.x, originY: current.y };
  }

  onPointerMove(event: PointerEvent): void {
    if (this.drag === null || this.drag.pointerId !== event.pointerId) {
      return;
    }
    const drag = this.drag;
    this.view.update((current) => ({
      ...current,
      x: drag.originX + event.clientX - drag.startX,
      y: drag.originY + event.clientY - drag.startY,
    }));
  }

  onPointerUp(event: PointerEvent): void {
    if (this.drag !== null && this.drag.pointerId === event.pointerId) {
      this.drag = null;
    }
  }

  transform(): string {
    const current = this.view();
    return `translate(${current.x} ${current.y}) scale(${current.zoom})`;
  }

  private zoomBy(factor: number, anchorX = 0, anchorY = 0): void {
    this.view.update((current) => {
      const zoom = Math.min(MAX_ZOOM, Math.max(MIN_ZOOM, current.zoom * factor));
      const ratio = zoom / current.zoom;
      // Keep the point under the anchor fixed while zooming.
      return {
        zoom,
        x: anchorX - (anchorX - current.x) * ratio,
        y: anchorY - (anchorY - current.y) * ratio,
      };
    });
  }

  private load(plan: string): void {
    const seq = ++this.requestSeq;
    const root = this.rootInput();
    this.status.set('loading');
    this.errorMessage.set(null);
    this.api
      .getGraph(plan, {
        root: root === '' ? undefined : root,
        depth: root === '' ? undefined : this.depthInput(),
        direction: this.directionInput(),
        include: this.includeClosed() ? 'closed' : undefined,
      })
      .pipe(takeUntilDestroyed(this.destroyRef))
      .subscribe({
        next: (raw) => {
          if (seq !== this.requestSeq) {
            return;
          }
          this.graph.set(parseGraph(raw));
          this.resetView();
          this.status.set('ready');
        },
        error: () => {
          if (seq !== this.requestSeq) {
            return;
          }
          this.status.set('error');
          this.errorMessage.set('Could not load the graph');
        },
      });
  }
}
