import { Fragment } from "react";
import { auth } from "@/auth";
import Link from "next/link";
import { redirect } from "next/navigation";
import { revalidatePath } from "next/cache";
import { Nav } from "@/components/Nav";
import { ActivateButton } from "@/components/ActivateButton";
import { StrategyOnOffButton } from "@/components/StrategyOnOffButton";
import { DeleteTenantButton } from "@/components/DeleteTenantButton";
import { RetryCleanupButton } from "@/components/RetryCleanupButton";
import { InviteUserButton } from "@/components/InviteUserButton";
import {
  getAdminTenants,
  AdminReadDisabledError,
  createTenantInvite,
  type AdminTenantItem,
} from "@/lib/adminBff";
import { getTenantEmails, type TenantEmails } from "@/lib/db";
import { mergeResidualTenants, type TenantGroup } from "@/lib/adminTenants";
import { postActivation } from "@/lib/adminActivation";
import { enableStrategy, disableStrategy } from "@/lib/adminOnboarding";
import { postTenantDelete } from "@/lib/adminTenantDelete";
import { postTenantResidualCleanup } from "@/lib/adminTenantResidualCleanup";
import { EMAIL_RE, ID_RE } from "@/lib/validation";

export const dynamic = "force-dynamic";

// Dark-by-default: the activate/deactivate buttons are only live when this flag is explicitly
// "true". Unset/anything-else => buttons rendered disabled (read-only list). The api-gateway
// activation route is itself dark (404s) until operator.activation.enabled is on, so even with this
// true the action degrades gracefully. Activation arms REAL money — keep it off until Phase E.
const ACTIVATION_ENABLED = process.env.OPERATOR_ACTIVATION_ENABLED === "true";

// Enable / Disable buttons on PAPER strategy rows (the `enabled` setting, not the kill switch). Same
// flag the onboard wizard's arm step uses; the gateway routes 404 without their own copy of it.
const STRATEGY_ENABLE_ENABLED =
  process.env.OPERATOR_STRATEGY_ENABLE_ENABLED === "true";

// Dark-by-default: the per-tenant "Delete" affordance is only rendered when this flag is explicitly
// "true" (and only for a NOT-live, all-dark tenant). Unset/anything-else => no delete affordance at
// all. The api-gateway delete route is itself dark (404s) and re-enforces the live/all-dark
// preconditions server-side (P0/P2), so this is the UI-side half of the same gate. Deleting a tenant
// is irreversible — keep it off until the operator cutover.
const TENANT_DELETE_ENABLED =
  process.env.OPERATOR_TENANT_DELETE_ENABLED === "true";

// Dark-by-default: the per-tenant "Invite user" affordance is only live when this flag is explicitly
// "true" (same flag the onboard page gates its invite step on). Unset/anything-else => the button
// renders disabled. The BFF create-invite route is itself dark (404s) until its own flag (plus
// dashboard.writer.enabled) is on, so the action degrades gracefully even if this is set ahead of it.
const TENANT_INVITE_ENABLED =
  process.env.OPERATOR_TENANT_INVITE_ENABLED === "true";

// Format an ISO timestamp as a UTC date for the "valid until" display. Server-rendered with an
// explicit UTC zone so it doesn't drift by render host. Fail-safe: a null/blank/unparseable value
// renders "unknown" rather than throwing a RangeError that would 500 the whole admin page (the BFF
// guarantees expires_at on VALID rows, so this only guards against a future contract drift).
function fmtDate(iso: string | null): string {
  if (!iso) {
    return "unknown";
  }
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? "unknown" : d.toISOString().slice(0, 10);
}

// Per-state presentation for a LIVE row's activation badge. The state strings come straight from the
// gate's classification (LivePromotionStateReader) so the dashboard shows the SAME disposition the
// live-promotion gate computes before each real BTO.
function activationBadge(item: AdminTenantItem): {
  label: string;
  className: string;
} {
  const slate = "border-slate-600 bg-slate-800 text-slate-300";
  const amber = "border-amber-500/40 bg-amber-500/10 text-amber-300";
  const red = "border-red-500/40 bg-red-500/10 text-red-300";
  const emerald = "border-emerald-500/40 bg-emerald-500/10 text-emerald-300";
  switch (item.activation_state) {
    case "VALID":
      return item.at_risk
        ? {
            label: `valid until ${fmtDate(item.expires_at)} · expiring soon`,
            className: amber,
          }
        : {
            label: `valid until ${fmtDate(item.expires_at)}`,
            className: emerald,
          };
    case "STALE":
      return { label: "stale — re-approve", className: red };
    case "DEACTIVATED":
      return { label: "deactivated", className: slate };
    case "CONFIG_CHANGED":
      return { label: "config changed — re-approve", className: red };
    case "ABSENT":
      return { label: "not activated", className: slate };
    default:
      return { label: item.activation_state, className: slate };
  }
}

export default async function AdminTenantsPage({
  searchParams,
}: {
  searchParams: { done?: string; error?: string; blocked_by?: string };
}) {
  // Independent reads — overlap the page's auth() with the BFF fetch (the config page's pattern).
  // The BFF fetch degrades to null when the admin-read route is dark (AdminReadDisabledError);
  // anything else propagates.
  const [session, adminRes, emailsByTenant] = await Promise.all([
    auth(),
    getAdminTenants().catch((e) => {
      if (e instanceof AdminReadDisabledError) {
        return null;
      }
      throw e;
    }),
    // Member + pending-invite emails (dashboard DB, dashboard_readonly). Fail-safe: any error
    // (e.g. the V6 invite-grant not yet applied) degrades to no emails — never 500s the page. Log
    // it so a PERSISTENT failure (grant reverted, DB unreachable) is observable, not silently
    // indistinguishable from "no invites".
    getTenantEmails().catch((e) => {
      console.error("admin/tenants: getTenantEmails failed, rendering no emails", e);
      return new Map<string, TenantEmails>();
    }),
  ]);

  // Coarse result banner from the activate/deactivate/delete redirect.
  let banner: { tone: "ok" | "err"; msg: string } | null = null;
  if (searchParams.done === "deleted") {
    banner = { tone: "ok", msg: "Tenant deleted." };
  } else if (searchParams.done === "cleaned") {
    banner = { tone: "ok", msg: "Residual data cleaned." };
  } else if (searchParams.done === "invited") {
    banner = { tone: "ok", msg: "Invite created." };
  } else if (searchParams.done === "enabled" || searchParams.done === "disabled") {
    banner = { tone: "ok", msg: `Strategy ${searchParams.done}.` };
  } else if (searchParams.done) {
    banner = { tone: "ok", msg: `Live ${searchParams.done}.` };
  } else if (searchParams.error) {
    const e = searchParams.error;
    if (e === "409") {
      // Delete blocked by a server-side precondition (live target / non-dark strategy). blocked_by
      // names the reason when the gateway supplied one.
      banner = {
        tone: "err",
        msg: searchParams.blocked_by
          ? `Blocked — ${searchParams.blocked_by}.`
          : "Blocked.",
      };
    } else if (e === "207") {
      // Partial teardown — some stores cleaned, one step failed. Safe to retry (idempotent).
      banner = { tone: "err", msg: "Partially deleted — retry." };
    } else if (e === "422") {
      banner = { tone: "err", msg: "Rejected — see the row's state." };
    } else if (e === "404") {
      // Activation not enabled. (A delete 404 = dark/flag off, but the delete button only renders
      // when the flag is on, so that path is unreachable from the UI.)
      banner = { tone: "err", msg: "Activation not enabled." };
    } else {
      banner = { tone: "err", msg: "Could not complete. Try again." };
    }
  }

  // Server action: re-verify operator, forward to the api-gateway, redirect with a coarse result.
  async function activationAction(formData: FormData) {
    "use server";
    const s = await auth();
    if (!s?.isOperator) {
      redirect("/admin/tenants?error=403");
    }
    const tenantId = String(formData.get("tenant_id") ?? "");
    const strategyId = String(formData.get("strategy_id") ?? "");
    const intent = String(formData.get("intent") ?? "");
    if (intent !== "activate" && intent !== "deactivate") {
      redirect("/admin/tenants?error=400");
    }
    const result = await postActivation(
      intent as "activate" | "deactivate",
      tenantId,
      strategyId,
    );
    revalidatePath("/admin/tenants");
    redirect(
      result.ok
        ? `/admin/tenants?done=${intent === "activate" ? "activated" : "deactivated"}`
        : `/admin/tenants?error=${result.status}`,
    );
  }

  // Server action for a PAPER row's Enable / Disable: re-verify operator, flip the strategy's
  // `enabled` setting through the operator routes, redirect with a coarse result.
  async function strategyOnOffAction(formData: FormData) {
    "use server";
    const s = await auth();
    if (!s?.isOperator) {
      redirect("/admin/tenants?error=403");
    }
    const tenantId = String(formData.get("tenant_id") ?? "");
    const strategyId = String(formData.get("strategy_id") ?? "");
    const intent = String(formData.get("intent") ?? "");
    if (intent !== "enable" && intent !== "disable") {
      redirect("/admin/tenants?error=400");
    }
    const result =
      intent === "enable"
        ? await enableStrategy(tenantId, strategyId)
        : await disableStrategy(tenantId, strategyId);
    revalidatePath("/admin/tenants");
    redirect(
      result.ok
        ? `/admin/tenants?done=${intent === "enable" ? "enabled" : "disabled"}`
        : `/admin/tenants?error=${result.status}`,
    );
  }

  // Server action: re-verify operator, enforce the type-to-confirm match, forward to the api-gateway
  // delete route, redirect with a coarse result. Belt-and-suspenders with the client modal and the
  // server-side P0/P2 preconditions — none of confirm/operator/live checks trust the browser alone.
  async function deleteTenantAction(formData: FormData) {
    "use server";
    const s = await auth();
    if (!s?.isOperator) {
      redirect("/admin/tenants?error=403");
    }
    const tenantId = String(formData.get("tenant_id") ?? "");
    const confirmTenantId = String(formData.get("confirm_tenant_id") ?? "");
    // Exact, case-sensitive match — reject a mismatch (or empty) before touching the gateway.
    if (!tenantId || confirmTenantId !== tenantId) {
      redirect("/admin/tenants?error=400");
    }
    const result = await postTenantDelete(tenantId, confirmTenantId);
    revalidatePath("/admin/tenants");
    if (result.ok) {
      redirect("/admin/tenants?done=deleted");
    }
    if (result.status === 409 && result.blockedBy) {
      redirect(
        `/admin/tenants?error=409&blocked_by=${encodeURIComponent(result.blockedBy)}`,
      );
    }
    redirect(`/admin/tenants?error=${result.status}`);
  }

  // Server action: re-verify operator, enforce the type-to-confirm match, forward to the api-gateway
  // residual-cleanup route, redirect with a coarse result. Converges a partially-deleted tenant
  // (strategy_config already gone, residual broker_credentials / dashboard rows remain). Mirrors
  // deleteTenantAction's auth/confirm/forward/redirect; the server re-enforces the rows==0 residual
  // precondition (409 NOT_RESIDUAL otherwise), so this UI gate is belt-and-suspenders.
  async function cleanupResidualAction(formData: FormData) {
    "use server";
    const s = await auth();
    if (!s?.isOperator) {
      redirect("/admin/tenants?error=403");
    }
    const tenantId = String(formData.get("tenant_id") ?? "");
    const confirmTenantId = String(formData.get("confirm_tenant_id") ?? "");
    // Exact, case-sensitive match — reject a mismatch (or empty) before touching the gateway.
    if (!tenantId || confirmTenantId !== tenantId) {
      redirect("/admin/tenants?error=400");
    }
    const result = await postTenantResidualCleanup(tenantId, confirmTenantId);
    revalidatePath("/admin/tenants");
    if (result.ok) {
      redirect("/admin/tenants?done=cleaned");
    }
    if (result.status === 409 && result.blockedBy) {
      redirect(
        `/admin/tenants?error=409&blocked_by=${encodeURIComponent(result.blockedBy)}`,
      );
    }
    redirect(`/admin/tenants?error=${result.status}`);
  }

  // Server action: create a per-tenant login invite by email. Re-verifies operator, validates the
  // tenant id + email, delegates to the BFF-routed createTenantInvite, redirects with a coarse result.
  // Mirrors the onboard page's inviteUserAction (same validation + createTenantInvite call); here the
  // result is surfaced via the shared redirect banner rather than an in-form banner.
  async function inviteUserAction(formData: FormData) {
    "use server";
    const s = await auth();
    if (!s?.isOperator) {
      redirect("/admin/tenants?error=403");
    }
    const tenant = String(formData.get("tenant_id") ?? "").trim();
    const email = String(formData.get("email") ?? "").trim();
    if (!ID_RE.test(tenant) || !EMAIL_RE.test(email)) {
      redirect("/admin/tenants?error=400");
    }
    const result = await createTenantInvite(tenant, email);
    revalidatePath("/admin/tenants");
    redirect(
      result.ok
        ? "/admin/tenants?done=invited"
        : `/admin/tenants?error=${result.status}`,
    );
  }

  const readDisabled = adminRes === null;
  const items: AdminTenantItem[] = adminRes?.items ?? [];

  // Group the flat per-(tenant, strategy) items by tenant_id, preserving first-seen order. The header
  // row carries the per-TENANT concerns (members/invites, invite/delete actions); the indented rows
  // beneath carry the per-STRATEGY data.
  const realGroups: TenantGroup[] = [];
  const groupIndex = new Map<string, number>();
  for (const it of items) {
    let idx = groupIndex.get(it.tenant_id);
    if (idx === undefined) {
      idx = realGroups.length;
      groupIndex.set(it.tenant_id, idx);
      realGroups.push({ tenantId: it.tenant_id, rows: [] });
    }
    realGroups[idx].rows.push(it);
  }

  // Phase 1 (partial-teardown visibility): append any tenant that has residual dashboard_user /
  // non-expired invite rows (the getTenantEmails key set) but NO strategy_config rows as a synthetic
  // `partial` group, so a tenant stranded mid-delete reappears in the list. See mergeResidualTenants
  // for the honesty note: this covers the dashboard-row residual class, NOT broker_credentials-only.
  const groups = mergeResidualTenants(realGroups, emailsByTenant.keys());

  // Per-tenant delete deletability + reason. Delete is PER-TENANT but the api-gateway delete route is
  // single-strategy-only and re-enforces the live / all-dark preconditions (P0/P2) server-side; this
  // computes an HONEST UI reason so the button is disabled-with-why instead of silently 409ing:
  //   • live            → a tenant with ANY live row is not deletable.
  //   • multiple strategies → the single-strategy delete route can't remove a multi-strategy tenant.
  //   • strategy active → belt-and-suspenders (only a live row can be VALID, already caught by "live").
  // AdminTenantItem exposes no `enabled` field, so the "strategy enabled" reason is omitted here (the
  // server still enforces the all-dark P2 check). Returns undefined when deletable.
  const deleteDisabledReason = (group: TenantGroup): string | undefined => {
    if (group.rows.some((r) => r.mode === "live")) {
      return "live tenant";
    }
    if (group.rows.length > 1) {
      return "multiple strategies";
    }
    if (group.rows.some((r) => r.activation_state === "VALID")) {
      return "strategy active";
    }
    return undefined;
  };

  return (
    <>
      <Nav tenantId={session?.tenantId} />
      <main className="mx-auto max-w-6xl px-4 py-6">
        <div className="mb-1 flex items-center justify-between">
          <h1 className="text-xl font-semibold text-slate-100">
            Operator · Tenants
          </h1>
          <Link
            href="/admin/onboard"
            className="rounded border border-slate-700 px-2 py-1 text-sm text-slate-300 hover:bg-slate-800 hover:text-white"
          >
            + Onboard tenant
          </Link>
        </div>
        <div className="mb-4 space-y-1 text-sm text-slate-400">
          <p>
            Every (tenant, strategy) with its broker account, the people who can
            sign into the tenant (bound members + still-pending invites), and its
            trading mode.
          </p>
          <p>
            <span className="font-medium text-slate-300">Activation</span> is a{" "}
            <span className="font-medium text-amber-300">
              real-money safety gate for live targets only
            </span>
            : an <code className="text-slate-300">alpaca-live</code> account must
            hold a valid 30-day live-promotion before it can place a real order
            (a stale or config-changed promotion blocks orders until
            re-approved). Paper targets show{" "}
            <span className="text-slate-500">—</span> because activation does not
            apply to them — whether a paper strategy trades is governed by its{" "}
            <code className="text-slate-300">enabled</code> flag and signal
            subscription, not this column.
          </p>
        </div>

        {banner && (
          <div
            className={
              banner.tone === "ok"
                ? "mb-4 rounded border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-sm text-emerald-300"
                : "mb-4 rounded border border-red-500/40 bg-red-500/10 px-3 py-2 text-sm text-red-300"
            }
          >
            {banner.msg}
          </div>
        )}

        {!ACTIVATION_ENABLED && (
          <p className="mb-4 text-sm text-slate-500">
            Activation controls not enabled (read-only).
          </p>
        )}

        {readDisabled ? (
          <p className="text-sm text-slate-400">
            Operator admin read not enabled.
          </p>
        ) : groups.length === 0 ? (
          <p className="text-sm text-slate-400">No tenants.</p>
        ) : (
          <div className="overflow-x-auto rounded border border-slate-800 bg-slate-900">
            <table className="min-w-full divide-y divide-slate-800 text-sm">
              <thead className="bg-slate-800/50">
                <tr>
                  <th className="px-3 py-2 text-left font-medium text-slate-400">
                    Strategy
                  </th>
                  <th className="px-3 py-2 text-left font-medium text-slate-400">
                    Broker target
                  </th>
                  <th className="px-3 py-2 text-left font-medium text-slate-400">
                    Account
                  </th>
                  <th className="px-3 py-2 text-left font-medium text-slate-400">
                    Mode
                  </th>
                  <th className="px-3 py-2 text-left font-medium text-slate-400">
                    Activation
                  </th>
                  <th className="px-3 py-2 text-left font-medium text-slate-400" />
                </tr>
              </thead>
              <tbody className="divide-y divide-slate-800">
                {groups.map((group) => {
                  const emails = emailsByTenant.get(group.tenantId);
                  const hasEmails =
                    emails &&
                    (emails.members.length > 0 || emails.pending.length > 0);
                  return (
                    <Fragment key={group.tenantId}>
                      {/* Per-tenant group header: tenant id + members/invites + per-tenant actions. */}
                      <tr className="bg-slate-800/30">
                        <td className="px-3 py-2 align-top" colSpan={4}>
                          <div className="flex items-center gap-2">
                            <span className="font-semibold text-slate-100">
                              {group.tenantId}
                            </span>
                            {group.partial && (
                              // Residual (partial-teardown) tenant: strategy_config was deleted but
                              // dashboard_user/invite rows remain. Phase 2 will wire a cleanup retry;
                              // the badge only marks it for now.
                              <span className="rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs text-amber-300">
                                Partial — retry cleanup
                              </span>
                            )}
                          </div>
                          {hasEmails ? (
                            <div className="mt-1 flex flex-col gap-0.5 text-xs">
                              {emails!.members.map((m) => (
                                <span key={`m-${m}`} className="text-slate-300">
                                  {m}
                                </span>
                              ))}
                              {emails!.pending.map((p) => (
                                <span
                                  key={`p-${p}`}
                                  className="text-amber-300/80"
                                >
                                  {p}{" "}
                                  <span className="text-amber-500/70">
                                    (pending)
                                  </span>
                                </span>
                              ))}
                            </div>
                          ) : (
                            <div className="mt-1 text-xs text-slate-500">
                              No members or invites
                            </div>
                          )}
                        </td>
                        <td
                          className="px-3 py-2 text-right align-top"
                          colSpan={2}
                        >
                          <div className="flex flex-wrap items-center justify-end gap-2">
                            {group.partial ? (
                              // Residual tenant has no strategy_config rows, so the normal per-tenant
                              // Delete would P0-409 on zero rows. Phase 2: render a LIVE "Retry
                              // cleanup" control (type-to-confirm) that forwards to the api-gateway
                              // residual-cleanup route — gated on the SAME tenant-delete flag so it
                              // stays dark until cutover. When the flag is off, keep the disabled
                              // placeholder so the row never exposes a dead/exploding control.
                              TENANT_DELETE_ENABLED ? (
                                <RetryCleanupButton
                                  tenantId={group.tenantId}
                                  action={cleanupResidualAction}
                                />
                              ) : (
                                <button
                                  type="button"
                                  disabled
                                  title="Cleanup retry not enabled"
                                  aria-label="Cleanup retry not enabled"
                                  className="cursor-not-allowed rounded border border-slate-700 px-2 py-1 text-sm text-slate-500"
                                >
                                  Retry cleanup
                                </button>
                              )
                            ) : (
                              <>
                                <InviteUserButton
                                  tenantId={group.tenantId}
                                  enabled={TENANT_INVITE_ENABLED}
                                  action={inviteUserAction}
                                />
                                {TENANT_DELETE_ENABLED && (
                                  <DeleteTenantButton
                                    tenantId={group.tenantId}
                                    disabledReason={deleteDisabledReason(group)}
                                    action={deleteTenantAction}
                                  />
                                )}
                              </>
                            )}
                          </div>
                        </td>
                      </tr>

                      {/* Per-strategy rows: indented beneath the header. */}
                      {group.rows.map((item) => {
                        const b =
                          item.mode === "live" ? activationBadge(item) : null;
                        const valid = item.activation_state === "VALID";
                        return (
                          <tr
                            key={`${item.tenant_id}:${item.strategy_id}`}
                            className="hover:bg-slate-800/50"
                          >
                            <td className="py-2 pl-8 pr-3 text-slate-200">
                              {item.strategy_id}
                              {/* The RUNTIME arm state — the truth of whether it trades. Shown next
                                  to the name so a DISABLED strategy reads clearly even when its
                                  activation badge (a separate, promotion-only state) says VALID. */}
                              {item.enabled === false ? (
                                <span className="ml-2 rounded border border-red-600/50 bg-red-950/40 px-1.5 py-0.5 text-xs text-red-300">
                                  disabled
                                </span>
                              ) : (
                                <span className="ml-2 rounded border border-emerald-600/50 bg-emerald-950/40 px-1.5 py-0.5 text-xs text-emerald-300">
                                  enabled
                                </span>
                              )}
                            </td>
                            <td className="px-3 py-2 text-slate-200">
                              {item.broker_target ?? "—"}
                            </td>
                            <td className="px-3 py-2">
                              <span className="font-mono text-slate-300">
                                {item.account_masked}
                              </span>
                            </td>
                            <td className="px-3 py-2">
                              {item.mode === "live" ? (
                                <span className="rounded border border-amber-600/60 bg-amber-950/40 px-1.5 py-0.5 text-xs text-amber-300">
                                  ● live
                                </span>
                              ) : (
                                <span className="rounded border border-slate-600 bg-slate-800 px-1.5 py-0.5 text-xs text-slate-300">
                                  paper
                                </span>
                              )}
                            </td>
                            <td className="px-3 py-2">
                              {b ? (
                                <span
                                  className={`rounded border px-1.5 py-0.5 text-xs ${b.className}`}
                                >
                                  {b.label}
                                </span>
                              ) : (
                                <span className="text-slate-500">—</span>
                              )}
                            </td>
                            <td className="px-3 py-2 text-right">
                              {item.mode === "live" && (
                                <div className="flex justify-end gap-2">
                                  {/* A VALID row can be renewed any time: re-running activation
                                      writes a fresh 30-day approval, so an expiry can be pushed
                                      out before it lapses rather than only after. */}
                                  <ActivateButton
                                    tenantId={item.tenant_id}
                                    strategyId={item.strategy_id}
                                    intent="activate"
                                    renew={valid}
                                    action={activationAction}
                                    writeEnabled={ACTIVATION_ENABLED}
                                  />
                                  {valid && (
                                    <ActivateButton
                                      tenantId={item.tenant_id}
                                      strategyId={item.strategy_id}
                                      intent="deactivate"
                                      action={activationAction}
                                      writeEnabled={ACTIVATION_ENABLED}
                                    />
                                  )}
                                </div>
                              )}
                              {item.mode !== "live" && (
                                <div className="flex justify-end gap-2">
                                  <StrategyOnOffButton
                                    tenantId={item.tenant_id}
                                    strategyId={item.strategy_id}
                                    intent={item.enabled === false ? "enable" : "disable"}
                                    action={strategyOnOffAction}
                                    writeEnabled={STRATEGY_ENABLE_ENABLED}
                                  />
                                </div>
                              )}
                            </td>
                          </tr>
                        );
                      })}
                    </Fragment>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </main>
    </>
  );
}
