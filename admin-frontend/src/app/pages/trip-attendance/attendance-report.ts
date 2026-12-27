import { AttendanceMark } from '../../models';

export interface AttendanceReportRow {
  no: string;
  name: string;
  bus: string;
  /** One entry per day, each holding that day's [morning, afternoon] marks. */
  days: AttendanceMark[][];
}

export interface AttendanceReport {
  /** Also the file name the browser suggests when saving. */
  documentTitle: string;
  heading: string;
  periodLabel: string;
  logoUrl: string;
  dayLabels: string[];
  rows: AttendanceReportRow[];
}

const MARKS: Record<AttendanceMark, { label: string; symbol: string }> = {
  present: { label: 'Present', symbol: '✓' },
  absent: { label: 'Absent', symbol: '✗' },
  pending: { label: 'Upcoming', symbol: '•' },
};

/** Names are typed in by parents, so they must never reach the page as markup. */
export function escapeHtml(value: string): string {
  const entities: Record<string, string> = { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' };
  return value.replace(/[&<>"']/g, char => entities[char]);
}

function badge(mark: AttendanceMark | undefined): string {
  if (!mark) return '<span class="none">–</span>';
  return `<span class="badge ${mark}">${MARKS[mark].symbol} ${MARKS[mark].label}</span>`;
}

function dayCell(marks: AttendanceMark[]): string {
  if (!marks.length) return '<td><span class="none">No data</span></td>';
  return `<td>
    <div class="trip"><span>AM</span>${badge(marks[0])}</div>
    <div class="trip"><span>PM</span>${badge(marks[1])}</div>
  </td>`;
}

/** Builds the branded, printable attendance page as a complete HTML document. */
export function buildAttendanceReport(report: AttendanceReport): string {
  const allMarks = report.rows.flatMap(row => row.days.flat());
  const count = (mark: AttendanceMark) => allMarks.filter(m => m === mark).length;
  const generated = new Date().toLocaleDateString('en-GB', { day: '2-digit', month: 'long', year: 'numeric' });

  const tableRows = report.rows.map(row => `
      <tr>
        <td class="no">${escapeHtml(row.no)}</td>
        <td class="name">${escapeHtml(row.name)}</td>
        <td>${escapeHtml(row.bus)}</td>
        ${row.days.map(dayCell).join('')}
      </tr>`).join('');

  return `<!DOCTYPE html>
<html lang="en">
<head>
  <meta charset="utf-8" />
  <title>${escapeHtml(report.documentTitle)}</title>
  <link href="https://fonts.googleapis.com/css2?family=Inter:wght@400;500;600;700&display=swap" rel="stylesheet" />
  <style>
    @page {
      size: A4 landscape;
      margin: 10mm 10mm 14mm;
      @bottom-left { content: "XulSafe · Trip attendance"; font: 8pt Inter, Arial, sans-serif; color: #6B7280; }
      @bottom-right { content: "Page " counter(page) " of " counter(pages); font: 8pt Inter, Arial, sans-serif; color: #6B7280; }
    }
    * { box-sizing: border-box; margin: 0; padding: 0; -webkit-print-color-adjust: exact; print-color-adjust: exact; }
    body { font-family: Inter, 'Segoe UI', Arial, sans-serif; font-size: 11px; color: #111827; }
    @media screen { body { padding: 24px; } }

    /* Same blue as the logo's own background, so the logo sits on it seamlessly. */
    header { display: flex; align-items: center; gap: 20px; background: #145CC0; color: #fff; border-radius: 12px; padding: 3px 24px 3px 8px; }
    header img { height: 84px; display: block; }
    header .heading { flex: 1; min-width: 0; border-left: 1px solid rgba(255, 255, 255, .3); padding: 4px 0 4px 20px; }
    h1 { font-size: 19px; font-weight: 700; overflow-wrap: anywhere; }
    header p { margin-top: 3px; font-size: 12px; color: #DBEAFE; }
    header .generated { text-align: right; white-space: nowrap; font-size: 10px; color: #DBEAFE; }
    header .generated strong { display: block; margin-top: 2px; font-size: 12px; color: #fff; }

    .summary { display: flex; gap: 10px; margin: 12px 0; }
    .summary div { flex: 1; border: 1px solid #E5E7EB; border-left: 4px solid #145CC0; border-radius: 8px; padding: 8px 12px; color: #6B7280; font-size: 10px; }
    .summary strong { display: block; font-size: 17px; color: #111827; }
    .summary .present { border-left-color: #10B981; }
    .summary .absent { border-left-color: #EF4444; }
    .summary .pending { border-left-color: #9CA3AF; }

    table { width: 100%; border-collapse: collapse; table-layout: fixed; }
    thead { display: table-header-group; }
    th { padding: 8px 10px; text-align: left; font-size: 9.5px; text-transform: uppercase; letter-spacing: .05em; color: #145CC0; background: #EFF4FF; border-bottom: 2px solid #145CC0; }
    th:nth-child(1) { width: 40px; }
    th:nth-child(2) { width: 150px; }
    th:nth-child(3) { width: 90px; }
    td { padding: 7px 10px; border-bottom: 1px solid #E5E7EB; overflow-wrap: anywhere; }
    tr { break-inside: avoid; }
    tbody tr:nth-child(even) { background: #F9FAFB; }
    .no { color: #145CC0; font-weight: 600; white-space: nowrap; }
    .name { font-weight: 600; }
    .trip { display: flex; align-items: center; gap: 6px; }
    .trip + .trip { margin-top: 4px; }
    .trip > span:first-child { width: 16px; font-size: 9px; color: #6B7280; }
    .badge { padding: 2px 8px; border-radius: 10px; font-size: 9.5px; font-weight: 600; white-space: nowrap; }
    .badge.present { background: #D1FAE5; color: #065F46; }
    .badge.absent { background: #FEE2E2; color: #991B1B; }
    .badge.pending { background: #F3F4F6; color: #4B5563; }
    .none { color: #6B7280; }
    .note { margin-top: 10px; font-size: 9.5px; color: #6B7280; }
  </style>
</head>
<body>
  <header>
    <img src="${escapeHtml(report.logoUrl)}" alt="XulSafe" />
    <div class="heading">
      <h1>${escapeHtml(report.heading)}</h1>
      <p>Trip attendance · ${escapeHtml(report.periodLabel)}</p>
    </div>
    <div class="generated">Generated<strong>${generated}</strong></div>
  </header>
  <section class="summary">
    <div><strong>${report.rows.length}</strong>${report.rows.length === 1 ? 'Student' : 'Students'}</div>
    <div class="present"><strong>${count('present')}</strong>Trips present</div>
    <div class="absent"><strong>${count('absent')}</strong>Trips absent</div>
    <div class="pending"><strong>${count('pending')}</strong>Trips upcoming</div>
  </section>
  <table>
    <thead>
      <tr>
        <th>#</th>
        <th>Student name</th>
        <th>Bus</th>
        ${report.dayLabels.map(label => `<th>${escapeHtml(label)}</th>`).join('')}
      </tr>
    </thead>
    <tbody>${tableRows}</tbody>
  </table>
  <p class="note">AM = morning trip, PM = afternoon trip</p>
</body>
</html>`;
}
