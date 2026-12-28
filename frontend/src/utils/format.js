const timeFormatter = new Intl.DateTimeFormat(undefined, { hour: '2-digit', minute: '2-digit' });
const dateFormatter = new Intl.DateTimeFormat(undefined, { month: 'short', day: 'numeric' });
const fullDateFormatter = new Intl.DateTimeFormat(undefined, {
  month: 'short',
  day: 'numeric',
  year: 'numeric',
});

// The API serializes LocalDateTime values without an offset
// (e.g. "2026-12-28T10:15:30"); JavaScript parses those as local time.
function toDate(value) {
  if (!value) return null;
  const date = new Date(value);
  return Number.isNaN(date.getTime()) ? null : date;
}

export function formatMessageTime(value) {
  const date = toDate(value);
  return date ? timeFormatter.format(date) : '';
}

/** Sidebar timestamp: time for today, a short date otherwise. */
export function formatChatDate(value) {
  const date = toDate(value);
  if (!date) return '';
  const now = new Date();
  const sameDay =
    date.getFullYear() === now.getFullYear() &&
    date.getMonth() === now.getMonth() &&
    date.getDate() === now.getDate();
  if (sameDay) return timeFormatter.format(date);
  if (date.getFullYear() === now.getFullYear()) return dateFormatter.format(date);
  return fullDateFormatter.format(date);
}

export function formatTokenTooltip(message) {
  const { promptTokens, completionTokens, totalTokens } = message;
  if (totalTokens == null) return undefined;
  const parts = [];
  if (promptTokens != null) parts.push(`prompt ${promptTokens}`);
  if (completionTokens != null) parts.push(`completion ${completionTokens}`);
  if (totalTokens != null) parts.push(`total ${totalTokens}`);
  return `Tokens: ${parts.join(' / ')}`;
}

export function initials(name) {
  if (!name) return '?';
  const cleaned = String(name).trim();
  return cleaned ? cleaned.charAt(0).toUpperCase() : '?';
}
