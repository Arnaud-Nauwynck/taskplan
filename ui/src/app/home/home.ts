import { Component, signal } from '@angular/core';

@Component({
  selector: 'tp-home',
  templateUrl: './home.html',
  styleUrl: './home.css',
})
export class Home {
  readonly title = signal('taskplan');
  readonly status = signal('UI placeholder: the API client comes with taskplan-624.5');
}
