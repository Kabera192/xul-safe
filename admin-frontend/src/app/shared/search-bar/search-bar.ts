import { Component, ElementRef, input, model, viewChild } from '@angular/core';

/**
 * The admin's one search field: icon, clear button, Escape to clear and a
 * blue focus ring. Use it as <app-search-bar [(value)]="searchTerm" />.
 * It fills its container; give it a width where it sits in a toolbar.
 */
@Component({
  selector: 'app-search-bar',
  standalone: true,
  templateUrl: './search-bar.html',
  styleUrl: './search-bar.scss',
})
export class SearchBar {
  readonly value = model('');
  readonly placeholder = input('Search');
  /** Read out by screen readers; defaults to the placeholder. */
  readonly label = input<string>();

  private readonly field = viewChild.required<ElementRef<HTMLInputElement>>('field');

  clear(): void {
    this.value.set('');
    this.field().nativeElement.focus();
  }
}
