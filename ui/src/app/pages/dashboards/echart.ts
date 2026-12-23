import { Component, DestroyRef, ElementRef, InjectionToken, afterNextRender, effect, inject, input, untracked, viewChild } from '@angular/core';
import * as echarts from 'echarts/core';
import { BarChart } from 'echarts/charts';
import { GridComponent, LegendComponent, TooltipComponent } from 'echarts/components';
import { CanvasRenderer } from 'echarts/renderers';
import type { ECharts, EChartsCoreOption } from 'echarts/core';

// Tree-shaken: only the chart types, components and renderer the dashboards use are bundled.
echarts.use([BarChart, GridComponent, LegendComponent, TooltipComponent, CanvasRenderer]);

/** Creates the chart on an element; tests replace it with a fake, since canvas is not available in jsdom. */
export type ChartFactory = (element: HTMLElement) => ECharts;

export const CHART_FACTORY = new InjectionToken<ChartFactory>('CHART_FACTORY', {
  providedIn: 'root',
  factory: () => (element: HTMLElement) => echarts.init(element),
});

/** One ECharts chart; the option is replaced whenever its input changes. */
@Component({
  selector: 'tp-echart',
  template: '<div class="chart" #host role="img" [attr.aria-label]="label()"></div>',
  styles: `
    :host {
      display: block;
      min-height: 240px;
    }
    .chart {
      width: 100%;
      height: 100%;
      min-height: 240px;
    }
  `,
})
export class EChart {
  readonly option = input.required<EChartsCoreOption>();
  readonly label = input('Chart');

  private readonly host = viewChild.required<ElementRef<HTMLElement>>('host');
  private readonly factory = inject(CHART_FACTORY);
  private chart: ECharts | null = null;

  constructor() {
    afterNextRender(() => {
      const chart = this.factory(this.host().nativeElement);
      chart.setOption(untracked(() => this.option()), true);
      this.chart = chart;
    });
    effect(() => {
      const option = this.option();
      untracked(() => this.chart?.setOption(option, true));
    });
    const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(() => this.chart?.resize());
    afterNextRender(() => {
      if (observer !== null) {
        observer.observe(this.host().nativeElement);
      }
    });
    inject(DestroyRef).onDestroy(() => {
      observer?.disconnect();
      this.chart?.dispose();
      this.chart = null;
    });
  }
}
