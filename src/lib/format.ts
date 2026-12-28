export function normalizePhoneNumber(raw: string): string {
  if (!raw) return '';
  const trimmed = raw.trim();
  if (!trimmed) return '';
  const compact = trimmed.replace(/[\s\-().]/g, '');
  if (/[a-zA-Z]/.test(compact)) return compact.toLowerCase();
  const digits = compact.replace(/[^0-9]/g, '');
  return digits || compact.toLowerCase();
}

export function phoneNumbersMatch(rawA: string, rawB: string): boolean {
  const a = normalizePhoneNumber(rawA);
  const b = normalizePhoneNumber(rawB);
  if (a === b) return true;
  if (!a || !b) return false;
  if (/^[0-9]+$/.test(a) && /^[0-9]+$/.test(b)) {
    const minLen = Math.min(a.length, b.length);
    if (minLen >= 7 && (a.endsWith(b) || b.endsWith(a))) return true;
    if (minLen >= 10 && a.slice(-10) === b.slice(-10)) return true;
    if (minLen >= 5 && Math.abs(a.length - b.length) <= 4 && (a.endsWith(b) || b.endsWith(a))) return true;
  }
  return false;
}

export function formatRelativeTime(ts: number): string {
  if (!ts || !Number.isFinite(ts)) return '';
  const now = new Date();
  const d = new Date(ts);
  const diffMs = now.getTime() - d.getTime();
  if (diffMs >= 0 && diffMs < 60_000) return '刚刚';
  if (diffMs >= 0 && diffMs < 3_600_000) return `${Math.floor(diffMs / 60_000)} 分钟前`;

  const hh = String(d.getHours()).padStart(2, '0');
  const mm = String(d.getMinutes()).padStart(2, '0');
  const startOfToday = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime();
  const startOfTarget = new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime();
  const dayDiff = Math.round((startOfToday - startOfTarget) / 86_400_000);

  if (dayDiff === 0) return `${hh}:${mm}`;
  if (dayDiff === 1) return `昨天 ${hh}:${mm}`;
  if (d.getFullYear() === now.getFullYear()) {
    return `${d.getMonth() + 1}/${d.getDate()} ${hh}:${mm}`;
  }
  return `${d.getFullYear()}/${d.getMonth() + 1}/${d.getDate()}`;
}

export function extractVerificationCode(body: string): string | null {
  if (!body) return null;
  const hasHint = /(验证码|校验码|动态码|动态密码|确认码|安全码|口令|code|otp|passcode|pin|verify|verification)/i.test(body);
  if (!hasHint) return null;
  const patterns = [
    /(?:验证码|校验码|动态码|动态密码|确认码|安全码|口令|code|otp|passcode|pin)\s*(?:为|是|:|：|is)?\s*[「【\["'(\s]*([0-9]{4,8})/i,
    /\b([0-9]{4,8})\b(?=[^0-9]{0,20}(?:验证码|校验码|动态码|有效|minutes|mins|code|otp))/i,
    /(?<![0-9+-])\b([0-9]{4,8})\b(?![0-9-])/,
  ];
  for (const re of patterns) {
    const m = body.match(re);
    if (m?.[1]) return m[1];
  }
  return null;
}

export async function copyText(text: string): Promise<boolean> {
  if (!text) return false;
  try {
    if (navigator.clipboard?.writeText) {
      await navigator.clipboard.writeText(text);
      return true;
    }
  } catch {
    // Fallback below
  }
  try {
    const ta = document.createElement('textarea');
    ta.value = text;
    ta.style.position = 'fixed';
    ta.style.opacity = '0';
    document.body.appendChild(ta);
    ta.select();
    const ok = document.execCommand('copy');
    document.body.removeChild(ta);
    return ok;
  } catch {
    return false;
  }
}
