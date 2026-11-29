import { useEffect, useRef } from 'react';
import { Button, Icon } from '@enterprise-ui/react';

/**
 * A "Show log" button at the bottom right of the wizard step that expands the live log of the
 * current detection (branch lookup, git clone, inspection) below it.
 */
export function DetectionLog({ lines, open, onToggle }: { lines: string[]; open: boolean; onToggle: () => void }) {
  const end = useRef<HTMLPreElement>(null);
  useEffect(() => {
    if (open && end.current) end.current.scrollTop = end.current.scrollHeight;
  }, [open, lines.length]);
  return (
    <div className="sy-detect-log">
      <div className="sy-detect-log-bar">
        <Button size="sm" variant="tertiary" icon={<Icon name="document-text" />} aria-expanded={open} aria-controls="detection-log" onClick={onToggle}>
          {open ? 'Hide log' : 'Show log'}
        </Button>
      </div>
      {open && (
        <pre id="detection-log" ref={end} className="sy-code-block sy-detect-log-output" aria-live="polite" aria-label="Detection log">
          {lines.length ? lines.join('\n') : 'Waiting for output…'}
        </pre>
      )}
    </div>
  );
}
