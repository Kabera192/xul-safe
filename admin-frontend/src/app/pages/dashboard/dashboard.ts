import { ChangeDetectorRef, Component, OnInit, inject } from '@angular/core';
import { CommonModule } from '@angular/common';
import { RouterLink } from '@angular/router';
import { NotificationService } from '../../services/notification.service';
import { AuthService } from '../../services/auth.service';
import { BusService } from '../../services/bus.service';
import { ConductorService } from '../../services/conductor.service';
import { StudentService } from '../../services/student.service';
import { JourneyService } from '../../services/journey.service';
import { IncidentService } from '../../services/incident.service';
import { RouteService } from '../../services/route.service';
import { BusAttendanceToday, Notification } from '../../models';
import { catchError, finalize, forkJoin, Observable, of, timeout } from 'rxjs';

/** One trip status counted across today's morning and afternoon trips. */
interface TripCount {
  total: number;
  morning: number;
  afternoon: number;
}

interface NotificationViewModel {
  id: number;
  type: string;
  title: string;
  message: string;
  time: string;
}

@Component({
  selector: 'app-dashboard',
  standalone: true,
  imports: [CommonModule, RouterLink],
  templateUrl: './dashboard.html',
  styleUrl: './dashboard.scss',
})
export class Dashboard implements OnInit {
  private notificationService = inject(NotificationService);
  private authService = inject(AuthService);
  private busService = inject(BusService);
  private studentService = inject(StudentService);
  private conductorService = inject(ConductorService);
  private journeyService = inject(JourneyService);
  private incidentService = inject(IncidentService);
  private routeService = inject(RouteService);
  private cdr = inject(ChangeDetectorRef);

  notificationsLoading = false;
  notificationsFailed = false;
  statsLoading = false;
  /** Names of the sections whose data could not be loaded. */
  failedSections: string[] = [];

  stats = this.buildStats();

  // null means the data isn't available, which is not the same as zero.
  todayTrips: {
    scheduled: TripCount | null;
    inProgress: TripCount | null;
    completed: TripCount | null;
    studentsTransported: number | null;
  } = {
    scheduled: null,
    inProgress: null,
    completed: null,
    studentsTransported: null
  };

  schoolBuses: Array<{ id: string; route: string; status: 'active' | 'inactive' }> = [];

  busAttendance: Array<{
    date: string;
    bus: string;
    route: string;
    totalStudents: number | null;
    present: number | null;
    absent: number | null;
    trips: Array<{ label: string; status: string }>;
  }> = [];

  notifications: NotificationViewModel[] = [];

  ngOnInit(): void {
    this.loadDashboardData();
    this.loadNotifications();
  }

  loadDashboardData(): void {
    this.statsLoading = true;
    this.failedSections = [];
    const failed: string[] = [];

    // One failing request yields null and is reported; the rest still show.
    const load = <T>(section: string, request: Observable<T>): Observable<T | null> =>
      request.pipe(
        timeout(10000),
        catchError((error) => {
          console.error(`Failed to load ${section}:`, error);
          failed.push(section);
          return of(null);
        })
      );

    forkJoin({
      buses: load('buses', this.busService.getAll()),
      students: load('students', this.studentService.getAllAdmin()),
      conductors: load('conductors', this.conductorService.getAll()),
      todayAttendance: load('journeys and attendance', this.journeyService.getTodayAttendanceSummary()),
      absentToday: load('absences', this.studentService.getAbsentTodayCount()),
      incidents: load('incidents', this.incidentService.getAll()),
      routes: load('routes', this.routeService.getAll())
    }).pipe(
      finalize(() => {
        this.statsLoading = false;
        this.cdr.detectChanges();
      })
    ).subscribe(({ buses, students, conductors, todayAttendance, absentToday, incidents, routes }) => {
      this.failedSections = failed;

      const startOfToday = new Date().setHours(0, 0, 0, 0);
      this.stats = this.buildStats({
        buses: buses?.filter((bus) => bus.status === 'ACTIVE').length,
        students: students?.length,
        conductors: conductors?.length,
        incidents: incidents?.filter((incident) => (incident.createdAt ?? 0) >= startOfToday).length,
        absent: absentToday
      });

      this.schoolBuses = (buses ?? []).slice(0, 3).map((bus) => ({
        id: bus.plateNumber,
        route: bus.routeId == null
          ? 'No route assigned'
          : routes?.find((route) => route.id === bus.routeId)?.name ?? 'Route unavailable',
        status: bus.status === 'ACTIVE' ? 'active' : 'inactive'
      }));

      // Today's trips overview — every bus on a route has a morning and an
      // afternoon trip, each counted on its own from today's actual tracking
      // records, not whether the bus is generally "active". "Students Today" is how many have actually boarded
      // or been dropped off so far today, not the total student headcount.
      const countByStatus = (status: BusAttendanceToday['tripStatus']): TripCount | null => {
        if (!todayAttendance) return null;
        const morning = todayAttendance.filter((b) => b.morningStatus === status).length;
        const afternoon = todayAttendance.filter((b) => b.afternoonStatus === status).length;
        return { total: morning + afternoon, morning, afternoon };
      };
      this.todayTrips = {
        scheduled: countByStatus('SCHEDULED'),
        inProgress: countByStatus('IN_PROGRESS'),
        completed: countByStatus('COMPLETED'),
        studentsTransported: todayAttendance?.reduce((sum, b) => sum + (b.present ?? 0), 0) ?? null
      };

      const today = this.formatDate(new Date());
      const statusLabel: Record<BusAttendanceToday['tripStatus'], string> = {
        SCHEDULED: 'Scheduled',
        IN_PROGRESS: 'In Progress',
        COMPLETED: 'Completed'
      };
      this.busAttendance = (todayAttendance ?? []).slice(0, 5).map((bus) => ({
        date: today,
        bus: bus.plateNumber,
        route: bus.routeName ?? 'N/A',
        totalStudents: students?.filter((s) => s.busId === bus.busId).length ?? null,
        present: bus.present,
        absent: bus.absent,
        trips: [
          { label: 'Morning', status: statusLabel[bus.morningStatus] },
          { label: 'Afternoon', status: statusLabel[bus.afternoonStatus] }
        ]
      }));

      this.cdr.detectChanges();
    });
  }

  /** Every section that failed to load, notifications included, for the error banner. */
  get missingSections(): string[] {
    return this.notificationsFailed ? [...this.failedSections, 'notifications'] : this.failedSections;
  }

  hasFailed(section: string): boolean {
    return this.failedSections.includes(section);
  }

  private buildStats(counts: {
    buses?: number; students?: number; conductors?: number; incidents?: number; absent?: number | null;
  } = {}) {
    const show = (count?: number | null) => (count == null ? 'N/A' : String(count));
    return [
      { label: 'Available buses', value: show(counts.buses), sublabel: 'buses', icon: 'bus' },
      { label: 'Students', value: show(counts.students), sublabel: 'students', icon: 'students' },
      { label: 'Conductors', value: show(counts.conductors), sublabel: 'staff', icon: 'present' },
      { label: 'Incidents', value: show(counts.incidents), sublabel: 'today', icon: 'incidents' },
      { label: 'Absent today', value: show(counts.absent), sublabel: 'students', icon: 'absent' },
    ];
  }

  loadNotifications(): void {
    const user = this.authService.getCurrentUser();
    if (!user?.id) {
      this.notificationsFailed = true;
      return;
    }

    this.notificationsLoading = true;
    this.notificationsFailed = false;

    this.notificationService.getUnreadForUser(user.id).pipe(
      timeout(10000),
      finalize(() => {
        this.notificationsLoading = false;
        this.cdr.detectChanges();
      })
    ).subscribe({
      next: (notifications) => {
        this.notifications = notifications.map(n => this.mapNotificationToViewModel(n));
      },
      error: (error) => {
        console.error('Failed to load notifications:', error);
        this.notifications = [];
        this.notificationsFailed = true;
      }
    });
  }

  /** Reloads only what failed, so data that loaded fine doesn't flicker. */
  retry(): void {
    if (this.failedSections.length > 0) {
      this.loadDashboardData();
    }
    if (this.notificationsFailed) {
      this.loadNotifications();
    }
  }

  private mapNotificationToViewModel(notification: Notification): NotificationViewModel {
    return {
      id: notification.id || 0,
      type: notification.type?.toLowerCase() || 'info',
      title: notification.title,
      message: notification.message,
      time: this.formatTime(notification.createdAt)
    };
  }

  private formatTime(dateStr?: string): string {
    if (!dateStr) return 'Just now';
    const date = new Date(dateStr);
    const now = new Date();
    const diffMs = now.getTime() - date.getTime();
    const diffMins = Math.floor(diffMs / 60000);

    if (diffMins < 1) return 'Just now';
    if (diffMins < 60) return `${diffMins} min ago`;
    const diffHours = Math.floor(diffMins / 60);
    if (diffHours < 24) return `${diffHours} hour${diffHours > 1 ? 's' : ''} ago`;
    const diffDays = Math.floor(diffHours / 24);
    return `${diffDays} day${diffDays > 1 ? 's' : ''} ago`;
  }

  private formatDate(date: Date): string {
    const day = String(date.getDate()).padStart(2, '0');
    const month = String(date.getMonth() + 1).padStart(2, '0');
    const year = date.getFullYear();
    return `${day}/${month}/${year}`;
  }
}
