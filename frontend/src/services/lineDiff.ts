export interface DiffLine {
  kind: 'same' | 'added' | 'removed';
  text: string;
}

/**
 * Line diff of two short texts (a Caddyfile is a few hundred lines) using a
 * longest-common-subsequence table. Unchanged runs longer than `context`
 * lines around changes are collapsed into a single "…" marker.
 */
export function lineDiff(before: string, after: string, context = 3): (DiffLine | { kind: 'skip'; count: number })[] {
  const a = before.split('\n');
  const b = after.split('\n');
  const lcs: number[][] = Array.from({ length: a.length + 1 }, () => new Array<number>(b.length + 1).fill(0));
  for (let i = a.length - 1; i >= 0; i--) {
    for (let j = b.length - 1; j >= 0; j--) {
      lcs[i][j] = a[i] === b[j] ? lcs[i + 1][j + 1] + 1 : Math.max(lcs[i + 1][j], lcs[i][j + 1]);
    }
  }
  const lines: DiffLine[] = [];
  let i = 0;
  let j = 0;
  while (i < a.length && j < b.length) {
    if (a[i] === b[j]) {
      lines.push({ kind: 'same', text: a[i] });
      i++;
      j++;
    } else if (lcs[i + 1][j] >= lcs[i][j + 1]) {
      lines.push({ kind: 'removed', text: a[i++] });
    } else {
      lines.push({ kind: 'added', text: b[j++] });
    }
  }
  while (i < a.length) lines.push({ kind: 'removed', text: a[i++] });
  while (j < b.length) lines.push({ kind: 'added', text: b[j++] });

  // Keep `context` unchanged lines around each change; collapse the rest.
  const near = lines.map((l, k) => l.kind !== 'same'
    || lines.slice(Math.max(0, k - context), k + context + 1).some((x) => x.kind !== 'same'));
  const out: (DiffLine | { kind: 'skip'; count: number })[] = [];
  for (let k = 0; k < lines.length; k++) {
    if (near[k]) {
      out.push(lines[k]);
      continue;
    }
    const last = out[out.length - 1];
    if (last?.kind === 'skip') last.count++;
    else out.push({ kind: 'skip', count: 1 });
  }
  return out;
}
