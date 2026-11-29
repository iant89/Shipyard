import { BusyIndicator } from '@enterprise-ui/react';

export type DetectionPhase = 'clone' | 'inspect';

/**
 * The Framework step's progress: "Cloning repository…" with a ring that fills as git reports
 * its progress, then "Inspecting repository…" with a plain spinner.
 */
export function DetectionProgress({ phase, percent }: { phase: DetectionPhase; percent: number | null }) {
  if (phase === 'inspect') return <BusyIndicator active delay={0} size="lg" text="Inspecting repository…" />;
  return (
    <div className="sy-detect-progress" role="status">
      <ProgressRing percent={percent} label="Cloning repository" />
      <span>Cloning repository…</span>
    </div>
  );
}

const SIZE = 48;
const STROKE = 4;
const R = (SIZE - STROKE) / 2;
const C = 2 * Math.PI * R;

/** A determinate spinner: an arc filling to {@code percent}. Until git reports a percentage it spins. */
function ProgressRing({ percent, label }: { percent: number | null; label: string }) {
  const known = percent !== null;
  const value = known ? Math.max(0, Math.min(100, percent)) : 25;
  return (
    <div className={`sy-progress-ring${known ? '' : ' sy-progress-ring-spinning'}`} role="progressbar" aria-label={label}
      aria-valuemin={0} aria-valuemax={100} aria-valuenow={known ? value : undefined}>
      <svg width={SIZE} height={SIZE} viewBox={`0 0 ${SIZE} ${SIZE}`} aria-hidden="true">
        <circle cx={SIZE / 2} cy={SIZE / 2} r={R} fill="none" stroke="var(--eui-color-border-subtle)" strokeWidth={STROKE} />
        <circle className="sy-progress-ring-arc" cx={SIZE / 2} cy={SIZE / 2} r={R} fill="none" stroke="var(--eui-color-primary)" strokeWidth={STROKE}
          strokeLinecap="round" strokeDasharray={C} strokeDashoffset={C * (1 - value / 100)} transform={`rotate(-90 ${SIZE / 2} ${SIZE / 2})`} />
      </svg>
      {known && <span className="sy-progress-ring-value">{value}%</span>}
    </div>
  );
}
