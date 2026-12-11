import Link from "next/link";
import type { ReactNode } from "react";
import { MobileBottomNav } from "@/components/MobileBottomNav";

export interface NavLink {
  href: string;
  label: string;
}

// The site header: brand, link row, and an account area supplied by the caller (tenant switcher +
// sign-out on the dashboard). Takes everything as props so it renders without a session.
export function NavHeader({
  links,
  accountBlock,
}: {
  links: NavLink[];
  accountBlock: ReactNode;
}) {
  const primary = links.slice(0, 4);
  const more = links.slice(4);
  return (
    <header className="border-b border-slate-800 bg-slate-900">
      {/* Two rows on desktop: brand + account on top, the links on their own row below. One shared
          row ran out of width once there were a dozen links, so the last link, the brand and the
          account controls each wrapped separately. */}
      <div className="mx-auto max-w-6xl px-4">
        <div className="flex items-center justify-between gap-4 py-3">
          <span className="whitespace-nowrap font-semibold text-slate-100">
            Tenant Dashboard
          </span>
          <div className="hidden items-center gap-3 whitespace-nowrap text-sm text-slate-400 sm:flex">
            {accountBlock}
          </div>
        </div>
        <nav className="hidden flex-wrap gap-x-5 gap-y-2 border-t border-slate-800 py-2 text-sm sm:flex">
          {links.map((l) => (
            <Link
              key={l.href}
              href={l.href}
              className="whitespace-nowrap text-slate-300 hover:text-white"
            >
              {l.label}
            </Link>
          ))}
        </nav>
      </div>

      <MobileBottomNav primary={primary} more={more}>
        {accountBlock}
      </MobileBottomNav>
    </header>
  );
}
