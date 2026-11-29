import type { CSSProperties, ReactNode } from "react";

// The home page's diagrams, hand-drawn as inline SVG on a grid. Every node and wire carries its
// place in the drawing order (--i); home.css turns the figure's scroll progress into each one's
// own 0..1, so the drawing inks itself in as it scrolls into view. `g` names the part of the
// system an element belongs to, which the pinned scene uses to dim everything else.

const order = (i: number) => ({ "--i": i }) as CSSProperties;

function Node({
  x, y, w, h = 44, t, s, i, g, kind = "",
}: {
  x: number; y: number; w: number; h?: number; t: string; s?: string; i: number; g?: string; kind?: string;
}) {
  const cx = x + w / 2;
  const mid = y + h / 2;
  return (
    <g className={`n ${kind}`} data-g={g} style={order(i)}>
      <rect x={x} y={y} width={w} height={h} />
      <text className="t" x={cx} y={s ? mid - 2 : mid + 4.5} textAnchor="middle">{t}</text>
      {s && <text className="s" x={cx} y={mid + 13} textAnchor="middle">{s}</text>}
    </g>
  );
}

function Wire({
  d, i, g, l, lx, ly, anchor = "middle", dash, flow, both,
}: {
  d: string; i: number; g?: string; l?: string; lx?: number; ly?: number;
  anchor?: "start" | "middle" | "end"; dash?: boolean; flow?: boolean; both?: boolean;
}) {
  return (
    <g className={dash ? "w dash" : "w"} data-g={g} style={order(i)}>
      <path className="line" d={d} pathLength={dash ? undefined : 1} markerEnd="url(#home-arrow)" markerStart={both ? "url(#home-arrow)" : undefined} />
      {flow && <path className="flow" d={d} pathLength={1} />}
      {l && <text className="l" x={lx} y={ly} textAnchor={anchor}>{l}</text>}
    </g>
  );
}

function Figure({
  no, title, steps, viewBox, label, caption, children,
}: {
  no: number; title: string; steps: number; viewBox: string; label: string; caption: ReactNode; children: ReactNode;
}) {
  return (
    <figure className="fig" data-scroll="0.75" style={{ "--steps": steps } as CSSProperties}>
      <div className="cap"><span><b>Fig. {no}</b> · {title}</span><span>Not to scale</span></div>
      <div className="draw">
        <svg viewBox={viewBox} role="img" aria-label={label}>{children}</svg>
      </div>
      <figcaption>{caption}</figcaption>
    </figure>
  );
}

/** One arrowhead for every figure on the page. */
export function FigureDefs() {
  return (
    <svg width="0" height="0" style={{ position: "absolute" }} aria-hidden="true">
      <defs>
        <marker id="home-arrow" viewBox="0 0 10 10" refX="9" refY="5" markerWidth="7" markerHeight="7" orient="auto-start-reverse">
          <path className="arrowhead" d="M0 0 10 5 0 10z" />
        </marker>
      </defs>
    </svg>
  );
}

export function SystemFigure() {
  return (
    <Figure
      no={1} title="System" steps={22} viewBox="0 0 1000 540"
      label="System diagram: a signal reader starts workflows in Temporal; three worker services poll Temporal; the execution service talks to the broker; the dashboard reads and writes through one backend."
      caption={<><b>Reading it</b>Solid lines carry requests in the direction of the arrow; dashed lines are optional calls. Two services are not drawn: a REST gateway for audit and kill-switch operations, and the job that derives the audit ledger.</>}
    >
      <Node x={10} y={110} w={140} t="Chat channel" s="vetted authors" i={0} g="1" kind="ext" />
      <Wire d="M150 132H225" i={1} g="1" l="messages" lx={187} ly={124} />
      <Node x={225} y={110} w={165} t="Signal reader" s="Python · headless browser" i={2} g="1" />
      <Wire d="M307 154V200" i={3} g="1" l="close intent" lx={315} ly={181} anchor="start" dash />
      <Node x={225} y={200} w={165} t="Intent classifier" s="full or partial close" i={3} g="1" />
      <Wire d="M390 132H470" i={4} g="1 2" l="starts" lx={430} ly={124} flow />

      <Node x={470} y={40} w={140} h={184} t="Temporal" s="workflow history" i={5} g="2 3 4" kind="hot" />
      <Node x={680} y={14} w={180} h={222} t="" i={6} g="2 3" kind="frame" />
      <text className="k" x={690} y={30} style={order(6)}>Workers · Java 21</text>
      <Wire d="M610 62H690" i={7} g="2" l="poll" lx={650} ly={54} both />
      <Node x={690} y={40} w={160} t="Orchestrator" s="workflows · risk · audit" i={7} g="2" />
      <Wire d="M610 132H690" i={8} g="3" both />
      <Node x={690} y={110} w={160} t="Execution" s="one per broker + env" i={8} g="3" />
      <Wire d="M610 202H690" i={9} g="3" both />
      <Node x={690} y={180} w={160} t="Market data" s="equity + option streams" i={9} g="3" />
      <Wire d="M850 132H915" i={10} g="3" l="orders" lx={882} ly={124} flow />
      <Wire d="M850 202H915" i={11} g="3" l="quotes" lx={882} ly={194} />
      <Node x={915} y={110} w={80} h={114} t="Broker" s="paper / live" i={11} g="3" kind="ext" />

      <Wire d="M770 236V290" i={12} g="4" l="jOOQ" lx={778} ly={268} anchor="start" />
      <Node x={690} y={290} w={160} h={50} t="Postgres 16" s="ledger · config · journal" i={13} g="4 5" kind="store" />

      <Node x={10} y={400} w={140} t="Operator" s="a person" i={14} g="5" kind="ext" />
      <Wire d="M150 422H225" i={15} g="5" l="HTTPS" lx={187} ly={414} />
      <Node x={225} y={400} w={165} t="Dashboard" s="Next.js · gated sign-in" i={16} g="5" />
      <Wire d="M390 422H470" i={17} g="5" l="HTTP" lx={430} ly={414} />
      <Node x={470} y={400} w={140} t="Dashboard BFF" s="reads + writes" i={18} g="5" />
      <Wire d="M540 400V224" i={19} g="5" l="Query · Update" lx={548} ly={318} anchor="start" flow />
      <Wire d="M610 422H770V340" i={20} g="5" l="reads" lx={690} ly={414} />
      <Wire d="M390 502H540V444" i={21} g="5" l="token-bound" lx={465} ly={494} />
      <Node x={225} y={480} w={165} t="MCP server" s="read tools for AI clients" i={22} g="5" />
    </Figure>
  );
}

const OPENERS = [
  ["Copied signal", "CopytradeSignalWorkflow", "M210 92H330V140H380"],
  ["Watchlist leg", "WatchlistTriggerWorkflow", "M210 162H380"],
  ["Manual entry", "operator, with a quote preview", "M210 232H300V204H380"],
  ["Adoption", "orphan found by reconciliation", "M210 302H330V226H380"],
] as const;
const EXITS = [
  "Author's exit", "Profit target / stop", "Trailing stop", "Time stop",
  "Expiry · end of day", "Kill-switch cascade", "Operator command",
];

export function OwnershipFigure() {
  return (
    <Figure
      no={2} title="Who owns a position" steps={17} viewBox="0 0 1000 392"
      label="Four ways to open a position all hand it to one PositionWorkflow, which listens to fills, prices and timers and can leave through seven exits."
      caption={<><b>Reading it</b>Four ways in, one owner, seven ways out. Whatever opened the position, the exit code is the same code.</>}
    >
      {OPENERS.map(([t, s, d], n) => (
        <g key={t}>
          <Node x={10} y={70 + n * 70} w={200} t={t} s={s} i={n} />
          <Wire d={d} i={n + 1} flow={n === 0} />
        </g>
      ))}
      <text className="l" x={255} y={154} textAnchor="middle" style={order(2)}>on fill</text>
      <Node x={380} y={20} w={220} h={40} t="Fills · prices · timers" i={5} kind="ext" />
      <Wire d="M490 60V120" i={6} l="signals" lx={498} ly={95} anchor="start" />
      <Node x={380} y={120} w={220} h={124} t="PositionWorkflow" s="one owner until flat" i={5} kind="hot" />
      <Node x={330} y={320} w={150} h={50} t="Kill switch" s="per strategy" i={8} />
      <Node x={500} y={320} w={150} h={50} t="Account loss cap" s="per tenant" i={8} />
      <Wire d="M405 320V244" i={9} dash />
      <Wire d="M575 320V244" i={9} l="risk breach" lx={583} ly={288} anchor="start" dash />
      <text className="l" x={645} y={174} textAnchor="middle" style={order(10)}>exit</text>
      {EXITS.map((t, n) => (
        <g key={t}>
          <Wire d={`M600 182H690V${31 + n * 54}H780`} i={10 + n} />
          <Node x={780} y={14 + n * 54} w={210} h={34} t={t} i={11 + n} />
        </g>
      ))}
    </Figure>
  );
}

const STATES = [
  ["Pending entry", ["limit order with a time limit", "one bounded re-peg", "fill by stream or reconcile"]],
  ["Open", ["option price stream subscribed", "targets and stops armed", "timers for close and expiry"]],
  ["Partly closed", ["author trims, or partial target", "trailing stop on the rest"]],
  ["Closing", ["reprice ladder toward the bid", "every step written to the ledger"]],
  ["Flat", ["profit and loss booked", "loss-limit totals updated", "workflow ends"]],
] as const;

export function LifecycleFigure() {
  return (
    <Figure
      no={3} title="Position states" steps={10} viewBox="0 0 1010 160"
      label="A position moves from pending entry to open, optionally partly closed, then closing, then flat."
      caption={<><b>Reading it</b>Left to right is the normal path; the arc is a full exit that skips the partial stage. Each state lists what the workflow is doing while it is there.</>}
    >
      {STATES.map(([t, notes], n) => (
        <g key={t}>
          <Node x={5 + n * 211} y={40} w={160} h={46} t={t} i={n * 2} kind={n === 4 ? "hot" : ""} />
          {n < 4 && <Wire d={`M${165 + n * 211} 63H${216 + n * 211}`} i={n * 2 + 1} flow />}
          <g className="n" style={order(n * 2 + 1)}>
            {notes.map((line, k) => (
              <text key={line} className="s" x={85 + n * 211} y={108 + k * 16} textAnchor="middle">{line}</text>
            ))}
          </g>
        </g>
      ))}
      <Wire d="M296 40C400 2 620 2 718 40" i={9} l="full exit" lx={507} ly={8} dash />
    </Figure>
  );
}

const GATES = [
  ["Signal", "typed payload", "ext"],
  ["Author + age", "whitelist, fresh", ""],
  ["Kill switch", "live state query", ""],
  ["Position cap", "max open at once", ""],
  ["Portfolio", "5 opt-in limits", ""],
  ["Broker probe", "buying power, opt-in", ""],
  ["Order intent", "journal, then send", "hot"],
] as const;

export function GatesFigure() {
  return (
    <Figure
      no={4} title="Entry gates" steps={14} viewBox="0 0 1010 204"
      label="An entry passes five gates in series before it becomes an order; any failure, timeout or outage rejects it."
      caption={<><b>Reading it</b>An entry has to pass every gate, in order. There is no path around one: an error inside a gate takes the same downward line as a refusal.</>}
    >
      {GATES.map(([t, s, kind], n) => (
        <g key={t}>
          <Node x={8 + n * 146} y={24} w={116} h={50} t={t} s={s} i={n * 2} kind={kind} />
          {n < 6 && <Wire d={`M${124 + n * 146} 49H${154 + n * 146}`} i={n * 2 + 1} flow />}
          {n > 0 && n < 6 && <Wire d={`M${66 + n * 146} 74V146`} i={n * 2 + 1} dash />}
        </g>
      ))}
      <Node x={100} y={146} w={690} h={42} t="Reject, and write it to the ledger" s="a failed check, a timeout and a broker outage all count as no" i={13} kind="store" />
    </Figure>
  );
}

export function DemoFigure() {
  return (
    <Figure
      no={5} title="This demo" steps={12} viewBox="0 0 1110 290"
      label="A visitor reaches a static web server through a caching edge. A separate poller fetches delayed, filtered data with a token and writes files the web server can only read. The pod has no route to the trading services."
      caption={<><b>Reading it</b>The only thing a visitor can reach holds no credential and makes no outbound call. The only thing that holds a credential cannot be reached. Between them is a folder of files.</>}
    >
      <Node x={20} y={100} w={130} h={60} t="Visitor" s="any browser" i={0} kind="ext" />
      <Wire d="M150 130H205" i={1} l="GET" lx={177} ly={122} />
      <Node x={205} y={100} w={140} h={60} t="Caching edge" s="holds each file 3 s" i={2} />
      <Wire d="M345 130H415" i={3} l="miss" lx={373} ly={122} />
      <Node x={400} y={66} w={530} h={128} t="" i={4} kind="frame" />
      <text className="k" x={410} y={84} style={order(4)}>Isolated pod · no DNS · no cluster identity</text>
      <Node x={415} y={100} w={130} h={60} t="Web server" s="static, no secrets" i={4} />
      <Wire d="M600 130H545" i={5} l="read" lx={572} ly={122} />
      <Node x={600} y={100} w={130} h={60} t="Memory volume" s="six JSON files" i={6} kind="store" />
      <Wire d="M785 130H730" i={7} l="write" lx={757} ly={122} flow />
      <Node x={785} y={100} w={130} h={60} t="Poller" s="token + publish gate" i={8} />
      <Wire d="M915 130H975" i={9} l="token" lx={953} ly={122} />
      <Node x={975} y={100} w={125} h={60} t="Preview API" s="15 min behind" i={10} kind="hot" />
      <Wire d="M665 194V236" i={11} l="no route" lx={679} ly={219} anchor="start" dash />
      <g className="n" style={order(11)}>
        <path className="x" d="M658 206l14 14M672 206l-14 14" />
      </g>
      <Node x={485} y={236} w={360} h={40} t="Trading services · database · internet" i={12} kind="ext" />
    </Figure>
  );
}
