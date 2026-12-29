import { Component, OnInit, inject, ChangeDetectorRef } from '@angular/core';
import { CommonModule } from '@angular/common';
import { FormsModule } from '@angular/forms';
import { JourneyService } from '../../services/journey.service';
import { AttendanceMark } from '../../models';
import { catchError, finalize, timeout, of } from 'rxjs';
import { buildAttendanceReport } from './attendance-report';
import { applySort, initialSortState, SortState, sortIndicator, toggleSort } from '../../shared/table-sort';
import { SearchBar } from '../../shared/search-bar/search-bar';

type AttendanceSortColumn = 'name' | 'bus';

type DayKey = 'mon' | 'tue' | 'wed' | 'thu' | 'fri';

type AttendanceRow = {
  no: string;
  name: string;
  bus: string;
  mon: AttendanceMark[];
  tue: AttendanceMark[];
  wed: AttendanceMark[];
  thu: AttendanceMark[];
  fri: AttendanceMark[];
};

@Component({
  selector: 'app-trip-attendance',
  standalone: true,
  imports: [CommonModule, FormsModule, SearchBar],
  templateUrl: './trip-attendance.html',
  styleUrl: './trip-attendance.scss',
})
export class TripAttendance implements OnInit {
  private journeyService = inject(JourneyService);
  private cdr = inject(ChangeDetectorRef);

  readonly days: { label: string; key: DayKey }[] = [
    { label: 'Monday', key: 'mon' },
    { label: 'Tuesday', key: 'tue' },
    { label: 'Wednesday', key: 'wed' },
    { label: 'Thursday', key: 'thu' },
    { label: 'Friday', key: 'fri' }
  ];
  /** Position in each day's marks matches the order the backend sends them. */
  readonly trips = [
    { short: 'AM', label: 'Morning' },
    { short: 'PM', label: 'Afternoon' }
  ];

  searchTerm = '';
  periodLabel = '';
  isLoading = false;
  errorMessage = '';

  // Detail side panel
  showDetailPanel = false;
  selectedRow: AttendanceRow | null = null;

  currentWeekStart: Date = this.getMonday(new Date());
  rows: AttendanceRow[] = [];
  sortState: SortState<AttendanceSortColumn> = initialSortState();

  ngOnInit(): void {
    this.loadAttendance();
  }

  loadAttendance(): void {
    this.isLoading = true;
    this.errorMessage = '';
    this.rows = [];
    this.updatePeriodLabel();

    const weekStartStr = this.formatDate(this.currentWeekStart);

    this.journeyService.getWeeklyAttendance(weekStartStr).pipe(
      timeout(10000),
      catchError((err) => {
        console.error('Failed to load attendance:', err);
        this.errorMessage = err.name === 'TimeoutError'
          ? 'Request timed out. Please try again.'
          : 'Failed to load attendance data.';
        return of([]);
      }),
      finalize(() => {
        this.isLoading = false;
        this.cdr.detectChanges();
      })
    ).subscribe((data) => {
      this.rows = data.map((item, index) => ({
        no: String(index + 1).padStart(2, '0'),
        name: item.childName || 'Unknown',
        bus: item.busPlateNumber || item.routeName || 'N/A',
        mon: item.mon || [],
        tue: item.tue || [],
        wed: item.wed || [],
        thu: item.thu || [],
        fri: item.fri || [],
      }));
      this.cdr.detectChanges();
    });
  }

  previousWeek(): void {
    this.currentWeekStart = new Date(this.currentWeekStart);
    this.currentWeekStart.setDate(this.currentWeekStart.getDate() - 7);
    this.loadAttendance();
  }

  nextWeek(): void {
    if (!this.canGoNext) return;
    this.currentWeekStart = new Date(this.currentWeekStart);
    this.currentWeekStart.setDate(this.currentWeekStart.getDate() + 7);
    this.loadAttendance();
  }

  /** Jump straight to the week containing an arbitrary picked date. */
  onDatePicked(value: string): void {
    if (!value) return;
    const [year, month, day] = value.split('-').map(Number);
    if (!year || !month || !day) return;
    this.currentWeekStart = this.getMonday(new Date(year, month - 1, day));
    this.loadAttendance();
  }

  /** The current week can't be navigated past — there's nothing to show yet. */
  get canGoNext(): boolean {
    return this.getMonday(new Date()).getTime() > this.currentWeekStart.getTime();
  }

  /** Caps the date picker so admins can't jump into a future week either. */
  get todayStr(): string {
    return this.formatDate(new Date());
  }

  private getMonday(date: Date): Date {
    const d = new Date(date);
    d.setHours(0, 0, 0, 0);
    const day = d.getDay();
    const diff = d.getDate() - day + (day === 0 ? -6 : 1);
    d.setDate(diff);
    return d;
  }

  /**
   * Builds a plain "yyyy-MM-dd" string from the Date's LOCAL calendar fields.
   * Using `toISOString()` here would convert to UTC first, which silently
   * shifts the date by a day for any timezone ahead of UTC in the early
   * morning — throwing off which week is requested from the backend.
   */
  private formatDate(date: Date): string {
    const year = date.getFullYear();
    const month = String(date.getMonth() + 1).padStart(2, '0');
    const day = String(date.getDate()).padStart(2, '0');
    return `${year}-${month}-${day}`;
  }

  private updatePeriodLabel(): void {
    const monthNames = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
    const start = this.currentWeekStart;
    const end = new Date(start);
    end.setDate(end.getDate() + 4);

    const startLabel = `${monthNames[start.getMonth()]} ${start.getDate()}`;
    const endLabel = start.getMonth() === end.getMonth()
      ? `${end.getDate()}`
      : `${monthNames[end.getMonth()]} ${end.getDate()}`;

    this.periodLabel = `${startLabel}–${endLabel}, ${end.getFullYear()}`;
  }

  statusFilter: 'all' | 'absent' | 'pending' | 'present' = 'all';

  get filteredRows(): AttendanceRow[] {
    const term = this.searchTerm.trim().toLowerCase();
    return this.rows.filter(row => {
      const matchesSearch = !term ||
        row.name.toLowerCase().includes(term) ||
        row.bus.toLowerCase().includes(term);
      return matchesSearch && this.rowMatchesStatusFilter(row);
    });
  }

  private rowMatchesStatusFilter(row: AttendanceRow): boolean {
    if (this.statusFilter === 'all') {
      return true;
    }
    const marks = [...row.mon, ...row.tue, ...row.wed, ...row.thu, ...row.fri];
    if (this.statusFilter === 'absent') {
      return marks.some(m => this.isAbsent(m));
    }
    if (this.statusFilter === 'pending') {
      return marks.some(m => this.isPending(m));
    }
    // 'present' — fully present this week: at least one recorded mark, none absent or pending.
    return marks.length > 0 && marks.every(m => this.isPresent(m));
  }

  get sortedRows(): AttendanceRow[] {
    return applySort(this.filteredRows, this.sortState, (row, column) => row[column]);
  }

  sort(column: AttendanceSortColumn): void {
    this.sortState = toggleSort(this.sortState, column);
  }

  sortArrow(column: AttendanceSortColumn): string {
    return sortIndicator(this.sortState, column);
  }

  isPresent(mark: AttendanceMark): boolean {
    return mark === 'present';
  }

  isPending(mark: AttendanceMark): boolean {
    return mark === 'pending';
  }

  isAbsent(mark: AttendanceMark): boolean {
    return mark === 'absent';
  }

  markLabel(mark: AttendanceMark | undefined): string {
    if (!mark) return 'No data';
    return { present: 'Present', absent: 'Absent', pending: 'Upcoming' }[mark];
  }

  openDetail(row: AttendanceRow): void {
    this.selectedRow = row;
    this.showDetailPanel = true;
  }

  closeDetail(): void {
    this.showDetailPanel = false;
    this.selectedRow = null;
  }

  downloadReport(): void {
    this.printPdf(this.sortedRows, 'Weekly attendance report', `Attendance — ${this.periodLabel}`);
  }

  downloadRowReport(row: AttendanceRow): void {
    this.printPdf([row], row.name, `${row.name} — Attendance — ${this.periodLabel}`);
  }

  private printPdf(rows: AttendanceRow[], heading: string, documentTitle: string): void {
    const html = buildAttendanceReport({
      documentTitle,
      heading,
      periodLabel: this.periodLabel,
      logoUrl: new URL('logo.png', document.baseURI).href,
      dayLabels: this.days.map(day => day.label),
      rows: rows.map(row => ({
        no: row.no,
        name: row.name,
        bus: row.bus,
        days: this.days.map(day => row[day.key]),
      })),
    });

    const win = window.open('', '_blank', 'width=1100,height=750');
    if (!win) return;

    // Print once the logo and font are in, but never wait on a slow network for long.
    let printed = false;
    const print = () => {
      if (printed || win.closed) return;
      printed = true;
      win.focus();
      win.print();
      win.close();
    };
    win.document.write(html);
    win.document.close();
    // Writing the document clears the window's listeners, so this has to come after it.
    if (win.document.readyState === 'complete') {
      setTimeout(print, 100);
    } else {
      win.addEventListener('load', () => setTimeout(print, 100));
    }
    setTimeout(print, 4000);
  }
}
