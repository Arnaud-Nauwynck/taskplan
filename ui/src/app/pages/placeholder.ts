import { ChangeDetectionStrategy, Component, input } from '@angular/core';

/**
 * Stands in for a page whose content comes in a later Web UI bead. The router binds the route's plan, id and type
 * parameters and the title from route data.
 */
@Component({
  selector: 'tp-placeholder',
  template: `
    <h1>{{ title() }}</h1>
    @if (plan(); as value) {
      <p>Plan <code>{{ value }}</code></p>
    }
    @if (id(); as value) {
      <p>Task <code>{{ value }}</code></p>
    }
    @if (type(); as value) {
      <p>Resource type <code>{{ value }}</code></p>
    }
    <p class="note">Not built yet.</p>
  `,
  styles: `
    .note {
      color: #5b6478;
    }
  `,
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class Placeholder {
  readonly title = input('');
  readonly plan = input<string>();
  readonly id = input<string>();
  readonly type = input<string>();
}
