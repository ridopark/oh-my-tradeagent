import type { Metadata } from "next";
import type { CSSProperties, ReactNode } from "react";
import "@fontsource-variable/archivo/wdth.css";
import "@fontsource-variable/source-serif-4/wght.css";
import "./home.css";
import { DemoFigure, FigureDefs, GatesFigure, LifecycleFigure, OwnershipFigure, SystemFigure } from "~/components/HomeFigures";
import { HomeMotion } from "~/components/HomeMotion";
import { HomeTheme, THEME_BOOT } from "~/components/HomeTheme";

// The demo's front page: what the system is and how it works, written as a technical reference.
// It is static text and drawings. It reads no data file and names nothing operational: no host,
// port, tenant, account or secret name belongs on this page (scripts/ops/demo_verify.mjs crawls it
// with the rest of the site).

export const metadata: Metadata = {
  title: "Trade agent · how it works",
  description: "Architecture of an options trading automation platform: durable workflows, a fail-closed risk pipeline, and a public demo that cannot reach the trading system.",
};

const at = (i: number) => ({ "--i": i }) as CSSProperties;

const STAGES: [string, string, string, [string, string][]][] = [
  ["Read", "A browser reads the channel", "A Python sidecar drives a headless browser, reads each rendered message from a vetted author and parses it into a typed signal. It never talks to a broker and keeps no state that correctness depends on.", [["Runs as", "Python 3.12 · Playwright"], ["Output", "Schema-checked signal"], ["Dedupe", "Workflow id, rejected if reused"]]],
  ["Persist", "The signal becomes durable", "The sidecar starts a Temporal workflow named after the signal. Every later step is recorded in workflow history, so a crash or a deploy resumes mid-trade instead of repeating or losing it.", [["Guarantee", "No double order, no lost order"], ["Engine", "Temporal · Java SDK 1.27"], ["Change rule", "Replay-safe, version-gated"]]],
  ["Gate", "Gates that fail closed", "Author and freshness, both kill switches and a position limit on every entry, then six opt-in portfolio gates that end in a broker buying-power probe. A timeout or an outage is treated as a refusal, and the refusal is written down.", [["Every entry", "6 checks"], ["Portfolio", "6 opt-in gates"], ["On doubt", "Reject"]]],
  ["Execute", "Bounded execution", "The intent is journaled before the broker is called. Entry orders carry a time limit and may chase the price once, under a ceiling. Fills arrive on a stream, with a poll and a reconcile at expiry behind it.", [["Fills", "Stream first"], ["Re-peg", "Once, capped"], ["Backstop", "Poll every 30 s"]]],
  ["Manage", "One owner per position", "The filled order is handed to a position workflow that owns it until it is flat. It listens to fills, option prices, timers and the operator, and decides every exit.", [["Exits", "7 paths"], ["Operator", "Trim · force exit · arm stop"], ["Orphans", "Adopted by a sweep"]]],
  ["Record", "An append-only record", "Decisions, refusals and fills are appended to an audit log whose rows are hash-chained per strategy. The role the service runs as cannot update or delete them, and a scheduled job re-derives the ledger from the log to check it is complete.", [["Store", "Postgres 16"], ["Shape", "Append-only, hash-chained"], ["Checked by", "Scheduled completeness job"]]],
];

const NOTES: [string, string, string[]][] = [
  ["Ingest", "Signals come from a chat channel that offers no API, so a headless browser reads what a person would see.", ["One image runs every reader role: signals with the daily watchlist, read-only chat mirrors, market-data collectors", "A second service classifies close messages as full or partial, in shadow first", "Payload types for both languages are generated from shared JSON Schemas"]],
  ["Orchestrate", "Temporal holds the truth about what is in flight. The trade path runs as activities on workers that poll it, so no order depends on one service reaching another; direct calls between services are kept to reads and administration.", ["24 workflow types: trading, risk, reconciliation, tenant lifecycle", "The orchestrator runs workflows plus risk, audit and config activities", "A change to a running workflow is version-gated so old histories still replay"]],
  ["Execute", "Execution and market data run as their own workers on their own queues, so a broker problem cannot stall decision-making.", ["One execution deployment per broker and environment; the strategy's target picks the queue", "Paper and live are separate queues, databases and credentials", "Bad option quotes are rejected at the feed: no bid, a repeat, or an uncorroborated outlier"]],
  ["Record", "Two stores, each with one job: workflow history for what is in flight, Postgres for what happened and what is configured.", ["Order intent journal written before the broker call", "Tenant and strategy config live in rows, edited only through workflows", "Broker credentials are envelope-encrypted and decrypted only inside execution"]],
  ["Operate", "People reach the system through one backend. Reads are queries; writes are workflow updates that are validated and audited.", ["Force exit, trim, stop and trailing-stop controls on open positions", "Position actions go to the workflow that owns the position, never to its rows", "A token-scoped, read-only server exposes the same data to AI assistants"]],
];

const SERVICES: [string, string, string][] = [
  ["Orchestrator", "Java 21 · Spring Boot · Temporal", "All workflows and most activities: risk gates, sizing, contract resolution, audit, kill switches, reconciliation."],
  ["Execution", "Java 21 · jOOQ", "Broker adapter. Order intent journal, fill stream listener, per-tenant credential resolution. One deployment per broker and environment."],
  ["Market data", "Java 21", "Equity and option price subscriptions, quote lookups, feed-health reporting, tick filtering."],
  ["API gateway", "Java 21", "REST front for audit queries, kill-switch operations, live activation and tenant administration. No worker of its own."],
  ["Dashboard BFF", "Java 21 · Spring Security", "The dashboard's only backend. Tenant-scoped reads, operator writes as workflow updates, and the filtered preview feed behind this demo."],
  ["Audit", "Java 21 · CLI job", "Derives and verifies the ledger from the append-only event log."],
  ["MCP server", "Python 3.12 · MCP SDK", "Read-only tools (positions, history, quotes, chains) for AI assistants, limited to the tenants a token is granted."],
  ["Signal reader", "Python 3.12 · Playwright", "Reads the source channel in a headless browser and starts workflows. Three deployments of one image."],
  ["Intent classifier", "Python 3.12", "Decides whether a close message means all of the position or a fraction of it. Runs in shadow until enforced."],
  ["Dashboard", "Next.js · TypeScript", "Operator console: live positions, history, config editor generated from the schema, onboarding."],
];

function Rule({ i, k, t, children }: { i: number; k: string; t: string; children: ReactNode }) {
  return (
    <li style={at(i)}>
      <i>{k}</i>
      <div><b>{t}</b><span>{children}</span></div>
    </li>
  );
}

function Tag({ no, name, right }: { no: string; name: string; right: string }) {
  return <div className="tag"><span><b>§ {no}</b> · {name}</span><span>{right}</span></div>;
}

export default function Home() {
  return (
    <div className="home" suppressHydrationWarning>
      <script dangerouslySetInnerHTML={{ __html: THEME_BOOT }} />
      <HomeMotion />
      <FigureDefs />
      <header className="bar gut">
        <div className="wrap">
          <span>Trade agent<span className="sub"> · technical reference</span></span>
          <nav aria-label="Sections">
            <a className="jump" href="#architecture">Architecture</a>
            <a className="jump" href="#risk">Risk</a>
            <a className="jump" href="#demo">Demo security</a>
            <a className="jump" href="#stack">Stack</a>
            <HomeTheme />
            <a className="go" href="/live/">Live demo →</a>
          </nav>
        </div>
        <span className="prog" aria-hidden="true" />
      </header>

      <main>
        <section className="hero gut">
          <div className="wrap">
            <div className="top"><span>Technical project reference</span><span>Options trading automation</span><span>Rev. 1360</span></div>
            <h1>Signal in.<br /><span>Position</span> out.</h1>
            <div className="lede">
              <div>
                <p>A multi-tenant platform that turns a trader&apos;s options calls and a daily watchlist into broker orders, then manages every position to its exit through durable workflows and a risk pipeline that fails closed. It trades real money, so it is built to stop.</p>
                <div className="cta"><a href="/live/">Watch it run →</a><a href="#pipeline">How it works ↓</a></div>
              </div>
              <table className="spec"><tbody>
                <tr><td>Services</td><td>9 + dashboard</td></tr>
                <tr><td>Workflow types</td><td>24</td></tr>
                <tr><td>Test files</td><td>480+</td></tr>
                <tr><td>Commits on main</td><td>1,360</td></tr>
                <tr><td>Stack</td><td>Java 21 · Python · Next.js</td></tr>
                <tr><td>Runs on</td><td>Kubernetes (k3s)</td></tr>
              </tbody></table>
            </div>
          </div>
        </section>

        <section className="sec gut" id="pipeline" data-scroll>
          <div className="wrap">
            <div className="ghost" aria-hidden="true">06</div>
            <Tag no="01" name="One signal, end to end" right="6 stages" />
            <h2>From a chat message to a <span>managed position</span></h2>
            <p className="intro">Follow one trade. Each stage hands the next a typed, recorded fact, and each one can say no.</p>
            <ol className="sheets">
              {STAGES.map(([name, t, p, kv], n) => (
                <li key={t} style={at(n)}>
                  <span className="strip">Stage 0{n + 1} · {name}</span>
                  <span className="num">0{n + 1}</span>
                  <div><h3>{t}</h3><p>{p}</p></div>
                  <dl className="kv">{kv.map(([k, v]) => <div key={k} style={{ display: "contents" }}><dt>{k}</dt><dd>{v}</dd></div>)}</dl>
                </li>
              ))}
            </ol>
          </div>
        </section>

        <section className="pin gut" id="architecture" data-pin={NOTES.length}>
          <div className="pin-in wrap">
            <Tag no="02" name="Architecture" right="Fig. 1" />
            <h2>Workers around a <span>durable core</span></h2>
            <div className="cols">
              <SystemFigure />
              <div>
                <ol className="notes">
                  {NOTES.map(([t, p, points], n) => (
                    <li key={t} data-n={n + 1}>
                      <i>0{n + 1}</i>
                      <h3>{t}</h3>
                      <p>{p}</p>
                      <ul>{points.map((x) => <li key={x}>{x}</li>)}</ul>
                    </li>
                  ))}
                </ol>
                <div className="dots" aria-hidden="true">{NOTES.map(([t], n) => <i key={t} data-n={n + 1} />)}</div>
              </div>
            </div>
          </div>
        </section>

        <section className="sec gut" data-scroll>
          <div className="wrap">
            <div className="ghost" aria-hidden="true">10</div>
            <Tag no="03" name="Services" right="What each one owns" />
            <h2>Ten deployables, <span>one job each</span></h2>
            <p className="intro">Service boundaries follow failure boundaries: the part that talks to the broker, the part that reads prices and the part that decides can each restart without taking the others down.</p>
            <div className="tbl" data-scroll>
              <table>
                <thead><tr><th>Service</th><th>Built with</th><th>Owns</th></tr></thead>
                <tbody>{SERVICES.map(([n, w, o]) => <tr key={n}><td>{n}</td><td>{w}</td><td>{o}</td></tr>)}</tbody>
              </table>
            </div>
          </div>
        </section>

        <section className="sec gut" id="lifecycle" data-scroll>
          <div className="wrap">
            <div className="ghost l" aria-hidden="true">07</div>
            <Tag no="04" name="Position lifecycle" right="Fig. 2 · Fig. 3" />
            <h2>Four ways in. <span>One owner.</span> Seven ways out.</h2>
            <p className="intro">A copied signal, a watchlist trigger, a hand-typed entry and a position found at the broker all converge on the same workflow. It holds the position until it is flat, so there is exactly one place where an exit can be decided.</p>
            <OwnershipFigure />
            <LifecycleFigure />
            <div className="rules" style={{ marginTop: 44 }} data-scroll>
              <div className="head"><h2>Exits are <span>layered.</span></h2><p>Each one covers a way the others can fail.</p></div>
              <ul className="list">
                <Rule i={0} k="A" t="The author&apos;s exit">A copied position closes, in full or in part, when the author calls it.</Rule>
                <Rule i={1} k="B" t="Profit target and stop">On watchlist entries: a hard stop below the entry premium, and a partial take-profit at a multiple of that risk.</Rule>
                <Rule i={2} k="C" t="Trailing stop">Follows the high-water mark and gives back a set share. Armed automatically after a partial, by the author&apos;s follow-up cue, or by the operator.</Rule>
                <Rule i={3} k="D" t="Time stop">Closes a watchlist position that has gone nowhere for too long.</Rule>
                <Rule i={4} k="E" t="Expiry and end of day">A timer flattens contracts expiring today ahead of the close. An end-of-day flatten for everything else is opt-in per strategy.</Rule>
                <Rule i={5} k="F" t="Kill-switch cascade">A tripped strategy switch signals its open positions to flatten at market.</Rule>
                <Rule i={6} k="G" t="Operator command">Force exit, trim and arm-stop arrive as validated workflow updates. A trim can only reduce, and never sells the last contract.</Rule>
              </ul>
            </div>
          </div>
        </section>

        <section className="sec gut" id="risk" data-scroll>
          <div className="wrap">
            <div className="ghost" aria-hidden="true">NO</div>
            <Tag no="05" name="Risk controls" right="Fig. 4" />
            <h2>Built to <span>stop.</span></h2>
            <p className="intro">The default answer to anything uncertain is no. A gate that cannot reach what it needs rejects the entry; it does not wave it through.</p>
            <GatesFigure />
            <div className="rules flip" style={{ marginTop: 44 }} data-scroll>
              <div className="head"><h2>Limits that <span>hold.</span></h2><p>Controls are only useful if they cannot be quietly loosened or bypassed.</p></div>
              <ul className="list">
                <Rule i={0} k="A" t="One loss limit across every strategy">A per-tenant workflow sums realized results and open mark-to-market on every heartbeat. Crossing the limit halts every new entry on the account and alerts; flattening the book is left as an operator decision.</Rule>
                <Rule i={1} k="B" t="Kill switch per strategy">Tripped by an operator, by deactivation or by an optional loss threshold, it blocks entries and flattens the strategy. Resetting the account switch shows open exposure and waits out a cooldown first.</Rule>
                <Rule i={2} k="C" t="Tighten-only settings">Position size, position count, capital weight and the account loss limit can be made stricter at any time; a looser value is refused. Going live is its own audited activation step.</Rule>
                <Rule i={3} k="D" t="No position without an owner">A scheduled sweep compares the broker&apos;s book with running workflows, adopts what it can match to a filled order and alerts on the rest.</Rule>
                <Rule i={4} k="E" t="Wrong account, no trade">Before trading, the account behind a credential is checked against the one the tenant declared.</Rule>
                <Rule i={5} k="F" t="Reduce-only operator actions">A trim is clamped on the server to less than what is actually held, so a mistyped size cannot oversell.</Rule>
                <Rule i={6} k="G" t="Sizing with a ceiling">Contracts are sized from a capital weight and clamped to a minimum and maximum per trade.</Rule>
              </ul>
            </div>
          </div>
        </section>

        <section className="sec gut" id="tenancy" data-scroll>
          <div className="wrap">
            <div className="ghost l" aria-hidden="true">N</div>
            <Tag no="06" name="Multi-tenancy" right="One fleet, many accounts" />
            <div className="rules" data-scroll>
              <div className="head"><h2>One fleet. <span>Many accounts.</span></h2><p>Tenant identity is resolved per signal and per request, never per deployment. Adding an account is a row, not a rollout.</p></div>
              <ul className="list">
                <Rule i={0} k="A" t="Config in the database">Tenant and strategy settings are rows, edited through workflows that validate, audit and refuse unsafe changes.</Rule>
                <Rule i={1} k="B" t="Encrypted broker credentials">Envelope-encrypted in a column. Only the execution service holds the key that unwraps them.</Rule>
                <Rule i={2} k="C" t="Schema-generated config editor">Shared JSON Schemas produce the Java types, the Python types and the dashboard&apos;s form fields. Continuous integration fails on drift.</Rule>
                <Rule i={3} k="D" t="Workflow-driven lifecycle">Creating a tenant, going live, deactivation and deletion run as workflows. Deletion refuses a live tenant; deactivation trips the kill switch, which flattens.</Rule>
                <Rule i={4} k="E" t="Two gates to sign in">An edge access list in front of the dashboard, then an invitation bound to the sign-in identity.</Rule>
                <Rule i={5} k="F" t="Per-tenant alerts">Each tenant has its own alert channel for rejections, order failures, floor breaches and tripped limits.</Rule>
              </ul>
            </div>
          </div>
        </section>

        <section className="sec gut" id="demo" data-scroll>
          <div className="wrap">
            <div className="ghost" aria-hidden="true">15</div>
            <Tag no="07" name="How this demo is secured" right="Fig. 5" />
            <h2>A public window on a <span>private system</span></h2>
            <p className="intro">The pages behind the “Live demo” link show a paper account with no login. The same platform trades real money, so the demo was designed so that taking it over gets an attacker nothing.</p>
            <DemoFigure />
            <div className="rules" style={{ marginTop: 44 }} data-scroll>
              <div className="head"><h2>Six <span>layers.</span></h2><p>Each assumes the one before it has already failed.</p></div>
              <ul className="list">
                <Rule i={0} k="A" t="A projection, not the API">The demo reads a purpose-built feed that names every field it publishes. Anything not named does not exist there.</Rule>
                <Rule i={1} k="B" t="Fifteen minutes behind">New positions and account totals appear after a delay, so the page cannot be used to trade against.</Rule>
                <Rule i={2} k="C" t="A token that can do one thing">Bound to the paper tenant, read-only, an exact list of routes, on its own port with its own small thread pool. The main port refuses it.</Rule>
                <Rule i={3} k="D" t="An independent publish gate">The poller re-checks every response against its own schema, value by value, and publishes nothing it does not recognise.</Rule>
                <Rule i={4} k="E" t="Static files at the edge">The web server has no credentials, no upstream and no scripting. It accepts reads only, under a content security policy that allows nothing from another origin.</Rule>
                <Rule i={5} k="F" t="A pod with one way out">No name resolution, no cluster identity, images pinned by digest, and a network policy allowing a single destination.</Rule>
              </ul>
            </div>
          </div>
        </section>

        <section className="sec gut" id="practice" data-scroll>
          <div className="wrap">
            <div className="ghost l" aria-hidden="true">QA</div>
            <Tag no="08" name="Engineering practice" right="How changes ship" />
            <div className="rules flip" data-scroll>
              <div className="head"><h2>Changes that <span>prove</span> themselves.</h2><p>Real money makes “it compiled” an expensive standard. Every change has to show its guard can fail.</p></div>
              <ul className="list">
                <Rule i={0} k="A" t="Test first, then falsify">A guard ships with a test, and the test is checked by breaking the guard on purpose to see it go red.</Rule>
                <Rule i={1} k="B" t="Replay safety">Workflow changes are replayed against recorded histories, so code running mid-trade keeps working across a deploy.</Rule>
                <Rule i={2} k="C" t="Phased, single-concern changes">Fixes ship as small pull requests in a planned order, each reviewed and each safe to deploy alone.</Rule>
                <Rule i={3} k="D" t="Gated deploys">Continuous integration diffs manifests against the live cluster and waits for approval. Restarts of trading services happen outside market hours.</Rule>
                <Rule i={4} k="E" t="Incidents become invariants">Each incident is traced through the broker record, the order journal, the ledger and workflow history, then turned into a test and a runbook.</Rule>
                <Rule i={5} k="F" t="Research with a kill rule">Strategy ideas are tested against pass criteria written down in advance, with forward tests frozen before their data exists. Most ideas were killed.</Rule>
                <Rule i={6} k="G" t="Measured, not assumed">Fill latency, quote update rates, overnight gaps and CI time were measured before designing around them.</Rule>
              </ul>
            </div>
          </div>
        </section>

        <section className="sec gut" id="stack" data-scroll>
          <div className="wrap">
            <Tag no="09" name="Stack and numbers" right="Counted from the repository" />
            <h2>The <span>datasheet.</span></h2>
            <ul className="tiles">
              <li><b>9</b><span>Backend services</span></li>
              <li><b>24</b><span>Workflow types</span></li>
              <li><b>480+</b><span>Test files</span></li>
              <li><b>770</b><span>Merged pull requests</span></li>
              <li><b>7</b><span>Exit paths per position</span></li>
              <li><b>12</b><span>Entry checks</span></li>
              <li><b>30+</b><span>Operations documents</span></li>
              <li><b>34</b><span>Recorded replay histories</span></li>
            </ul>
            <div className="stackgrid">
              <div><h3>Core</h3><ul><li>Java 21 · Spring Boot 3.4</li><li>Temporal · Java SDK 1.27</li><li>jOOQ · Postgres 16 · Redis</li><li>Maven multi-module</li></ul></div>
              <div><h3>Edges</h3><ul><li>Python 3.12 · Playwright</li><li>Next.js · TypeScript · Tailwind</li><li>JSON Schema contracts, generated types</li><li>Model Context Protocol server</li></ul></div>
              <div><h3>Operations</h3><ul><li>Kubernetes (k3s) · network policies</li><li>GitHub Actions · image digests</li><li>Prometheus · Micrometer</li><li>Tunnel + access gate at the edge</li></ul></div>
            </div>
          </div>
        </section>
      </main>

      <footer className="end gut">
        <div className="wrap">
          <h2>See it <span>run.</span></h2>
          <div className="links"><a href="/live/">Live positions →</a><a href="/status/">Status</a><a href="/portfolio/">Portfolio</a><a href="/orders/">Order history</a></div>
          <small>The demo pages show a paper-trading account used for testing. Fills are simulated and results are not those of a real-money account. Nothing here is investment advice or an offer of any service, and past results do not predict future results.</small>
        </div>
      </footer>
    </div>
  );
}
