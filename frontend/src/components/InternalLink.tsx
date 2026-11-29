import type { ReactNode } from 'react';
import { useNavigate } from 'react-router-dom';
import { Link } from '@enterprise-ui/react';
import { appHref } from '../app/platformMode';

/** A link to another page of the app, navigated client-side. */
export function InternalLink({ to, children }: { to: string; children: ReactNode }) {
  const navigate = useNavigate();
  return <Link href={appHref(to)} onClick={(e: React.MouseEvent) => { e.preventDefault(); navigate(to); }}>{children}</Link>;
}
