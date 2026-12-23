import {
  AfterViewInit,
  ChangeDetectionStrategy,
  Component,
  ElementRef,
  OnDestroy,
  effect,
  input,
  viewChild,
} from '@angular/core';
import { AllCommunityModule, ColDef, GridApi, ModuleRegistry, createGrid, themeQuartz } from 'ag-grid-community';

ModuleRegistry.registerModules([AllCommunityModule]);

/**
 * A read-only AG Grid Community grid (client-side row model) over rows that the caller derives from live stores.
 * When the rows change the grid is updated in place, keyed by {@link rowId}, so the sort and filter state survive.
 */
@Component({
  selector: 'tp-live-grid',
  template: '<div class="grid-host" #host></div>',
  styles: `
    :host {
      display: block;
      height: 100%;
    }

    .grid-host {
      height: 100%;
      min-height: 14rem;
      width: 100%;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class LiveGrid<T extends object> implements AfterViewInit, OnDestroy {
  readonly rows = input.required<readonly T[]>();
  readonly columns = input.required<ColDef<T>[]>();
  readonly rowId = input.required<(row: T) => string>();

  private readonly host = viewChild.required<ElementRef<HTMLElement>>('host');
  private grid: GridApi<T> | null = null;

  constructor() {
    effect(() => {
      const rows = [...this.rows()];
      this.grid?.setGridOption('rowData', rows);
    });
  }

  ngAfterViewInit(): void {
    this.grid = createGrid<T>(this.host().nativeElement, {
      columnDefs: this.columns(),
      theme: themeQuartz,
      defaultColDef: { sortable: true, resizable: true, filter: true },
      getRowId: (params) => this.rowId()(params.data),
      rowData: [...this.rows()],
      animateRows: false,
    });
  }

  ngOnDestroy(): void {
    this.grid?.destroy();
    this.grid = null;
  }
}
