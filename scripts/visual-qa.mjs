#!/usr/bin/env node
/**
 * Machine visual QA: start no servers. Drive a local Chromium/Edge via CDP
 * (Node 22 WebSocket, zero npm deps), capture screenshots, and assert what a
 * machine can actually settle. A pass without a screenshot is refused.
 *
 * Usage:
 *   node visual-qa.mjs --validate-only --scenario "1280x720: testid=save visible"
 *   node visual-qa.mjs --rank-a11y --tree ax.json --scenario "1280x720: testid=save visible"
 *   node visual-qa.mjs --url http://127.0.0.1:4173/ --out DIR \
 *     --scenario "700x400: text=Create visible" \
 *     --scenario "1280x720: css=.settings-panel visible" \
 *     --scenario "1280x720: testid=save click -> css=.saved visible" \
 *     --scenario "1280x720: css=canvas click@0.5,0.86 -> text=Placed visible" \
 *     --scenario "1280x720: testid=stage click -> wait 30 -> css=.fire visible" \
 *     --scenario "1280x720: testid=stage click -> wait-for=css=.hearth" \
 *     --scenario "1280x720: testid=dialog press=Escape -> testid=dialog hidden" \
 *     --scenario "1280x720: testid=field focused" \
 *     --scenario "1280x720: no-console-errors"
 *
 * Scenario grammar
 *   WxH: <matcher> <assertion> [-> <matcher> <assertion>]
 *   WxH: press=KEY
 *   WxH: <matcher> press=KEY
 *   WxH: no-console-errors
 *
 *   matcher    text=Label | css=SELECTOR | testid=VALUE | role=ROLE
 *              A bare label is read as text=Label, so the older
 *              "700x400:Create visible" still means what it did.
 *   assertion  visible | hidden | click | click@FX,FY | focused
 *              click@0.5,0.86 presses that fraction across and down the element's
 *              own box instead of its centre. For a full-window canvas the centre
 *              is the only point a plain `click` can ever reach.
 *              focused asserts document.activeElement is the matched element.
 *   press=KEY  send that key (keyDown then keyUp). KEY is Escape (Esc), Enter
 *              (Return), Tab, Space, ArrowUp, ArrowDown, ArrowLeft, ArrowRight,
 *              or one character. A matcher before it is focused first
 *              (`testid=dialog press=Escape`). A press does not have to change
 *              the DOM; say what should be true afterwards in the next step.
 *              An unknown key name is refused, not guessed.
 *   style=PROPERTY:VALUE
 *              the last word of a matcher step: the matched element's computed
 *              PROPERTY equals VALUE (`css=.lamp.red.on style=background-color:#e53935`).
 *              The page under test is only read. VALUE is resolved in a blank page
 *              of the same browser, so `#e53935`, `rgb(229,57,53)` and a named colour
 *              compare as the browser draws them, and var() is substituted with the
 *              element's own custom properties first. VALUE must mean the same on any
 *              element: a colour, a number, a px length, a keyword. em, rem, vw, vh,
 *              fr, a percentage of a size or a transform, inherit, currentcolor,
 *              light-dark(), a unitless line-height, auto or max-content on a size,
 *              and bolder or larger are refused before the run; write the value
 *              the browser computes, such as 30px, 700 or a colour (a failing step
 *              prints it). The serializations are compared exactly, with no case folding. A
 *              value the browser rejects, a var() this element does not define (with
 *              no fallback) or one that substitutes into no valid value, and an empty
 *              computed value all fail the step rather than pass it. Quote the whole
 *              PROPERTY:VALUE when it has spaces: `style="font-family:'Arial Black'"`;
 *              quotes inside it are CSS and are kept. One style= per step, as its
 *              last word. It waits for the element to exist, not to be visible, so
 *              `style=opacity:0.3` can judge an unlit lamp. This is what a selector
 *              cannot say: which colour a thing is painted, not only its class.
 *   wait N    a step of its own: hold for N seconds, then photograph the page.
 *              Everything else here judges a page 1.2 s after a click, which is
 *              blind to any UI that runs on its own clock — an animation, a
 *              staged scene, a countdown. A wait cannot fail and cannot be a
 *              scenario's only step: it produces evidence, it does not assert.
 *   wait-for=MATCHER
 *              poll until that matcher is visible, up to 15 s, then photograph.
 *              Unlike wait N it can fail: the control never appeared. A typed
 *              matcher is required (css= / testid= / role= / text=). A trailing
 *              `visible` is allowed and dropped, being what a wait-for already
 *              means; `hidden` and `click` are refused rather than swallowed.
 *
 * A word shaped like `verb=` that is not one of those verbs is an unknown step
 * and is refused. It used to be swallowed into the matcher value, so
 * `testid=save press=Escape` was a testid of "save press=Escape" and validate
 * called that fine. A `verb=` inside a quoted matcher value, or after a
 * backslash, is part of that value: `css=[data-label="x mode=y"]` is a
 * selector, not an unknown step named `mode`. An apostrophe inside a word
 * (`text=Don't Save press=Escape`) is part of the label. A quote starts a
 * span only when it is a delimiter with a matching closer, so that apostrophe
 * does not swallow the `press=`.
 *
 * `click` on its own asserts that clicking the element changes the page: the
 * DOM digest before and after must differ. Anything more specific belongs
 * after `->`, where it is written down instead of guessed.
 *
 * Nothing in this file knows the name of any project. An earlier version
 * matched `.mode-switch`, `.mobile-view-note` and the word "growing", which
 * are one application's private DOM — a generic tool that silently only works
 * on the app it was written against is worse than one that admits its scope.
 */
import { spawn, spawnSync } from "node:child_process";
import { existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as sleep } from "node:timers/promises";

const args = process.argv.slice(2);
function opt(name, fallback = null) {
  const i = args.indexOf(name);
  if (i < 0) return fallback;
  return args[i + 1] ?? fallback;
}
function opts(name) {
  const out = [];
  for (let i = 0; i < args.length; i++) if (args[i] === name && args[i + 1]) out.push(args[++i]);
  return out;
}

const url = opt("--url");
const outDir = opt("--out");
const browserBin = opt("--browser");
/**
 * How long a freshly navigated page may take to settle before step 1 (#38). A cold dev
 * server answers its first request while it is still optimising modules, so the page that
 * loads is not yet the app: step 1 then failed `no element matched` on the first scenario
 * only, and passed in every later one. Bounded; a page that is ready spends well under a
 * second of it.
 */
const readySeconds = (() => {
  const raw = Number(opt("--ready-seconds", "15"));
  return Number.isFinite(raw) && raw >= 0 ? Math.min(raw, 120) : 15;
})();

/**
 * Answer whether these scenarios are sayable at all, and start no browser.
 *
 * The grammar lives here, so the check that a contract is writable has to live here too:
 * a second copy in Overseer would be a second grammar, and the two would drift. Overseer runs
 * this at preflight, before the first vendor is paid — a typo in a scenario used to be
 * discovered by the browser stage, which is after an implementer and an independent
 * reviewer have both been billed for work nobody could look at.
 */
const validateOnly = args.includes("--validate-only");
/**
 * Rank an accessibility tree with no browser, the same shape as `--validate-only`.
 * The snapshot is only observable with a live page, so ranking — which is what
 * decides whether the control the scenario named is in the 60 nodes a human sees —
 * has to be askable of the adapter on its own. `--tree` is the AX nodes (and any
 * probe boxes) to rank.
 */
const rankOnly = args.includes("--rank-a11y");
const offline = validateOnly || rankOnly;

const scenarios = opts("--scenario");

if (!offline) {
  if (!url || !outDir) {
    console.error("usage: visual-qa.mjs --url URL --out DIR --scenario 'WxH: text=Label visible'");
    process.exit(2);
  }
  if (scenarios.length === 0) {
    fail("visual_qa_unavailable", "no scenarios given");
  }
}

const browser = offline ? null : (browserBin || findBrowser());
if (!offline && !browser) fail("visual_qa_unavailable", "no Chrome/Edge executable found");

if (!offline) mkdirSync(outDir, { recursive: true });

function fail(code, message, extra = {}) {
  const report = { ok: false, code, message, ...extra };
  try {
    mkdirSync(outDir, { recursive: true });
    writeFileSync(join(outDir, "visual-qa.json"), JSON.stringify(report, null, "\t") + "\n");
  } catch {
    /* still fail closed */
  }
  console.log(JSON.stringify(report));
  process.exit(code === "visual_qa_failed" ? 1 : 2);
}

// ---------------------------------------------------------------- scenarios

const ASSERTIONS = new Set(["visible", "hidden", "click", "focused"]);
/**
 * `click` may name where inside the element to press, as a fraction of its box:
 * `click@0.5,0.86` is halfway across and most of the way down. A canvas is one
 * element the size of the window, so without this the only reachable point is its
 * centre — which for a landscape is whatever happens to be in the middle of the
 * frame, and never the water, the sky or the shore a scenario means to test.
 */
const CLICK_AT = /^click@(-?\d*\.?\d+)\s*,\s*(-?\d*\.?\d+)$/i;

/**
 * Keys a scenario may name. Anything else (`press=Esacpe`, `press=ctrl`,
 * `press=constructor`) is a contract fault, not a key the page will never see.
 * A Map, not an object: `constructor` and `__proto__` are inherited properties
 * of an ordinary object, and looking them up returned a value with no key
 * fields, which dispatchKeyEvent then sent as a keyless event. `Esc` and
 * `Return` are the spellings people already write.
 */
const NAMED_KEYS = new Map([
  ["escape", { key: "Escape", code: "Escape", label: "Escape", vk: 27 }],
  ["esc", { key: "Escape", code: "Escape", label: "Escape", vk: 27 }],
  ["enter", { key: "Enter", code: "Enter", label: "Enter", vk: 13, text: "\r" }],
  ["return", { key: "Enter", code: "Enter", label: "Enter", vk: 13, text: "\r" }],
  ["tab", { key: "Tab", code: "Tab", label: "Tab", vk: 9 }],
  ["space", { key: " ", code: "Space", label: "Space", vk: 32, text: " " }],
  ["arrowup", { key: "ArrowUp", code: "ArrowUp", label: "ArrowUp", vk: 38 }],
  ["arrowdown", { key: "ArrowDown", code: "ArrowDown", label: "ArrowDown", vk: 40 }],
  ["arrowleft", { key: "ArrowLeft", code: "ArrowLeft", label: "ArrowLeft", vk: 37 }],
  ["arrowright", { key: "ArrowRight", code: "ArrowRight", label: "ArrowRight", vk: 39 }],
]);
const KNOWN_VERBS = new Set(["text", "css", "testid", "role", "press", "style"]);
/**
 * A CSS property name a `style=` step may compare: a standard (or vendor-prefixed) name, or a
 * custom property. Anything else is a typo the page would silently read as an empty string.
 */
const STYLE_PROPERTY = /^(--[a-z0-9_-]+|-?[a-z][a-z0-9-]*)$/i;

/** Index of the `)` that closes the `(` at `open`, skipping quoted strings, or -1. */
function closingParen(source, open) {
  let depth = 0;
  for (let index = open; index < source.length; index++) {
    const ch = source[index];
    if (ch === '"' || ch === "'") {
      const end = source.indexOf(ch, index + 1);
      if (end < 0) return -1;
      index = end;
    } else if (ch === "(") {
      depth++;
    } else if (ch === ")" && --depth === 0) {
      return index;
    }
  }
  return -1;
}

/** Every custom property name a value mentions, fallbacks included: reading one is harmless. */
function varNames(value) {
  // Case-insensitive like substituteVars: `VAR(--x)` is substituted, so its name is read too.
  return [...new Set([...String(value).matchAll(/\bvar\(\s*(--[A-Za-z0-9_-]+)/gi)].map((m) => m[1]))];
}

/**
 * Substitute var() the way the cascade does: a defined variable's value, else its fallback,
 * evaluated only when it is used, else nothing to compare. A fallback that is never reached
 * is never looked at, so `var(--local, var(--zzz))` with `--local` defined is fine. Quoted
 * strings are copied as they are. Returns {value} or {error, name}.
 */
function substituteVars(value, lookup) {
  const source = String(value);
  let out = "";
  for (let index = 0; index < source.length; index++) {
    const ch = source[index];
    if (ch === '"' || ch === "'") {
      const end = source.indexOf(ch, index + 1);
      if (end < 0) return { error: "unbalanced" };
      out += source.slice(index, end + 1);
      index = end;
      continue;
    }
    if (/^var\(/i.test(source.slice(index, index + 4)) && !(index > 0 && /[\w-]/.test(source[index - 1]))) {
      const close = closingParen(source, index + 3);
      if (close < 0) return { error: "unbalanced" };
      const inner = source.slice(index + 4, close);
      let comma = -1;
      for (let at = 0, depth = 0; at < inner.length; at++) {
        if (inner[at] === "(") depth++;
        else if (inner[at] === ")") depth--;
        else if (inner[at] === "," && depth === 0) { comma = at; break; }
      }
      const name = (comma < 0 ? inner : inner.slice(0, comma)).trim();
      const defined = lookup(name);
      if (defined) {
        out += defined;
      } else if (comma >= 0) {
        const fallback = substituteVars(inner.slice(comma + 1).trim(), lookup);
        if (fallback.error) return fallback;
        out += fallback.value;
      } else {
        return { error: "undefined_variable", name };
      }
      index = close;
      continue;
    }
    out += ch;
  }
  return { value: out.trim() };
}

/**
 * Properties whose computed value is a used length, so a percentage in them resolves against
 * this element's containing block or parent font, not against anything the scenario says.
 */
const LAYOUT_PERCENT = /^(width|height|(min-|max-)?(width|height|inline-size|block-size)|inline-size|block-size|(margin|padding)(-(top|right|bottom|left|block|inline)(-(start|end))?)?|top|right|bottom|left|inset(-(block|inline)(-(start|end))?)?|font-size|line-height|(row-|column-)?gap|flex-basis|text-indent|transform|translate|transform-origin|perspective-origin)$/;

/**
 * Sizes whose computed value is the used length, so a keyword that sizes from the layout
 * (`auto`, `max-content`) computes to whatever this element happens to measure.
 */
const USED_SIZE = /^((min-|max-)?(width|height|inline-size|block-size)|(margin|inset)(-(top|right|bottom|left|block|inline)(-(start|end))?)?|top|right|bottom|left|flex-basis)$/;

/**
 * bolder, lighter, larger or smaller where it is a weight or a size. In the `font` shorthand
 * only the words up to the size are those slots; after it come family names, and
 * `font:16px Bolder Sans` names a family.
 */
function relativeFontKeyword(property, plain) {
  const RELATIVE = /^(bolder|lighter|larger|smaller)$/i;
  if (property === "font-weight" || property === "font-size") {
    const found = plain.match(/\b(bolder|lighter|larger|smaller)\b/i);
    return found ? found[1] : null;
  }
  if (property !== "font") return null;
  for (const word of plain.split(",")[0].trim().split(/[\s/]+/)) {
    if (RELATIVE.test(word)) return word;
    if (/\d/.test(word) || /^(xx-small|x-small|small|medium|large|x-large|xx-large|xxx-large)$/i.test(word)) break;
  }
  return null;
}

/**
 * Why a value cannot be resolved anywhere but on this element, or null. Relative lengths,
 * viewport and container units, inherit-like keywords, currentcolor, attr() and env() all
 * mean something only in the element's own context; a percentage does in the layout
 * properties above. Colour functions keep their percentages: `hsl(0 100% 50%)` is a colour
 * anywhere. Custom properties are token lists and are never resolved, so any value is fine.
 */
function contextProblem(property, value) {
  if (property.startsWith("--")) return null;
  // Before colour functions are set aside: `color-mix(in srgb, currentcolor 50%, red)` and
  // `light-dark(red, blue)` follow this element's colour and colour scheme.
  // Strings and url() first: `url(/icons/currentcolor.svg)` names a file, not a colour.
  const unstrung = String(value).replace(/"[^"]*"|'[^']*'/g, '""').replace(/\burl\([^)]*\)/gi, "url()");
  const inColour = unstrung.match(/\b(currentcolor)\b|\b(light-dark)\(/i);
  if (inColour) return inColour[1] ? `"${inColour[1]}" depends on the element's ancestors`
    : "light-dark() depends on the element's color-scheme";
  // Strings, url() and colour functions are context-free whatever they contain.
  let plain = String(value).replace(/"[^"]*"|'[^']*'/g, '""');
  plain = plain.replace(/\burl\([^)]*\)/gi, "url()");
  for (;;) {
    const colour = plain.search(/\b(rgba?|hsla?|hwb|lab|lch|oklab|oklch|color|color-mix)\(/i);
    if (colour < 0) break;
    const open = plain.indexOf("(", colour);
    const close = closingParen(plain, open);
    if (close < 0) break;
    plain = plain.slice(0, colour) + "colour" + plain.slice(close + 1);
  }
  const unit = plain.match(/(?:\d|\.)\s*(r?em|r?ex|r?ch|r?cap|r?ic|r?lh|[sld]?v(?:w|h|i|b|min|max)|cq(?:w|h|i|b|min|max))\b/i);
  if (unit) return `"${unit[1]}" depends on the element's font or viewport`;
  if (/%/.test(plain) && LAYOUT_PERCENT.test(property)) return `a percentage of ${property} depends on the element's layout`;
  if (/(?:\d|\.)\s*fr\b/i.test(plain)) return `"fr" depends on the grid's size`;
  // A unitless line-height computes to px: 1.5 on a 20px font is 30px, on a blank one 24px.
  // So does calc(1.5). With no length in it and a number other than zero, it is a multiple.
  if (property === "line-height" && !/\d\s*(px|cm|mm|q|in|pt|pc)\b|%/i.test(plain)
      && /[1-9]/.test(plain)) {
    return "a number in line-height is a multiple of the element's font size";
  }
  // Not \b: it does not fire before the leading hyphen of -webkit-fill-available.
  const sizing = plain.match(/(?<![\w-])(auto|min-content|max-content|fit-content|stretch|-webkit-fill-available)(?![\w-])/i);
  if (sizing && USED_SIZE.test(property)) return `"${sizing[1]}" in ${property} computes to the size this element is laid out at`;
  const relative = relativeFontKeyword(property, plain);
  if (relative) return `"${relative}" is relative to the parent's font`;
  const keyword = plain.match(/\b(inherit|unset|revert|revert-layer|currentcolor)\b/i);
  if (keyword) return `"${keyword[1]}" depends on the element's ancestors`;
  const fn = plain.match(/\b(attr|env)\(/i);
  if (fn) return `${fn[1]}() depends on the element and its page`;
  return null;
}

/**
 * Runs in the blank resolver tab, never in the page under test. Is the value valid for the
 * property on a fresh declaration, and what does a plain, unpositioned element compute for
 * it? Relative URLs resolve against the tested page's base.
 */
const RESOLVE = `(request) => {
  const fresh = document.createElement("div").style;
  try { fresh.setProperty(request.property, request.value); } catch (e) { return { accepted: false }; }
  if (fresh.getPropertyValue(request.property) === "") return { accepted: false };
  let base = document.querySelector("base");
  if (!base) { base = document.createElement("base"); document.head.appendChild(base); }
  if (request.base) base.href = request.base;
  const probe = document.createElement("div");
  probe.style.setProperty(request.property, request.value);
  document.body.appendChild(probe);
  const resolved = getComputedStyle(probe).getPropertyValue(request.property).trim();
  probe.remove();
  return { accepted: true, resolved };
}`;

async function resolveExpected(resolver, property, value, base) {
  const answer = await resolver.send("Runtime.evaluate", {
    expression: `(${RESOLVE})(${JSON.stringify({ property, value, base })})`,
    returnByValue: true,
  });
  return answer.result?.value || { accepted: false };
}

/**
 * A blank page in the same browser, for resolving expected values. Opened once, and only when
 * a scenario has a style step. Its own background window, so the page under test stays the
 * visible, focused one: a tab that took the foreground would put the tested page's
 * requestAnimationFrame and timers into background throttling.
 */
async function openResolver(versionWs) {
  const port = (versionWs.match(/:(\d+)/) || [])[1] || "9222";
  const browserCdp = await Cdp.connect(versionWs);
  try {
    const { targetId } = await browserCdp.send("Target.createTarget",
      { url: "about:blank", newWindow: true, background: true });
    if (!targetId) throw new Error("browser did not open a page for resolving style values");
    const resolver = await Cdp.connect(`ws://127.0.0.1:${port}/devtools/page/${targetId}`);
    await resolver.send("Runtime.enable");
    return resolver;
  } finally {
    browserCdp.close();
  }
}

/**
 * `style=background-color:#e53935` or `style="font-family:'Arial Black'"` → {property, expected}.
 * One quoting form: quotes around the whole PROPERTY:VALUE belong to the step and are removed;
 * quotes inside the value are CSS and are kept, so `style="font-family:'a:b'"` asks for 'a:b'.
 */
function parseStyle(stepText, word) {
  let body = word.replace(/^style=/i, "").trim();
  if (body.length >= 2 && (body[0] === '"' || body[0] === "'") && body[body.length - 1] === body[0]) {
    body = body.slice(1, -1);
  }
  const colon = body.indexOf(":");
  const property = colon > 0 ? body.slice(0, colon).trim() : "";
  const expected = colon > 0 ? body.slice(colon + 1).trim() : "";
  if (!property || !expected) {
    throw new Error(`scenario "${stepText}": style= takes PROPERTY:VALUE, for example `
      + `"css=.lamp.red.on style=background-color:#e53935"`);
  }
  if (!STYLE_PROPERTY.test(property)) {
    throw new Error(`scenario "${stepText}": style= does not know the CSS property "${property}"`);
  }
  const relative = contextProblem(property.toLowerCase(), expected);
  if (relative) {
    throw new Error(`scenario "${stepText}": style= compares values that mean the same on any element `
      + `(a colour, a number, a px length, a keyword), and ${relative}. Write the value the browser `
      + `computes instead, such as 40px for 2em: a failing step prints it.`);
  }
  return { property: property.toLowerCase().startsWith("--") ? property : property.toLowerCase(), expected };
}

function canonicalKey(raw) {
  const name = String(raw ?? "").trim();
  if (!name || /\s/.test(name)) return null;
  const named = NAMED_KEYS.get(name.toLowerCase());
  if (named) {
    return {
      key: named.key,
      code: named.code,
      label: named.label,
      text: named.text,
      windowsVirtualKeyCode: named.vk,
      nativeVirtualKeyCode: named.vk,
    };
  }
  const chars = [...name];
  if (chars.length !== 1) return null;
  const ch = chars[0];
  const codePoint = ch.codePointAt(0);
  if (codePoint < 32 || codePoint === 127) return null;
  const upper = ch.toUpperCase();
  let code = "";
  let vk = ch.charCodeAt(0);
  if (upper >= "A" && upper <= "Z") {
    code = `Key${upper}`;
    vk = upper.charCodeAt(0);
  } else if (upper >= "0" && upper <= "9") {
    code = `Digit${upper}`;
    vk = upper.charCodeAt(0);
  }
  return { key: ch, code, label: ch, text: ch, windowsVirtualKeyCode: vk, nativeVirtualKeyCode: vk };
}

/**
 * Tokens a step verb can occupy: runs of non-space outside quotes.
 *
 * A CSS attribute is allowed to contain spaces and `verb=` text,
 * `css=[data-label="x mode=y"]`. Splitting that on whitespace treats `mode=y"]`
 * as a step. A single or double quote binds until its pair when it is a
 * delimiter that has a closer, and a backslash escapes the next character, so
 * `\"` does not end the value and `mode\=y` is not a step. An apostrophe
 * inside a word (`Don't`, `user's`) is not a delimiter: treating it as one
 * left the quote unclosed and hid `press=Escape` inside the label. The span
 * covers the original text, quotes included, so the selector that is stored
 * is the selector that was written.
 */
function isWordChar(ch) {
  return typeof ch === "string" && ch !== "" && /[\p{L}\p{N}_]/u.test(ch);
}

/** Index of the unescaped `quote` that closes the one at `open`, or -1. */
function matchingCloser(source, open, quote) {
  let escaped = false;
  for (let index = open + 1; index < source.length; index++) {
    const ch = source[index];
    if (escaped) {
      escaped = false;
      continue;
    }
    if (ch === "\\") {
      escaped = true;
      continue;
    }
    if (ch === quote) return index;
  }
  return -1;
}

function unquotedTokenSpans(text) {
  const source = String(text);
  const spans = [];
  let start = -1;
  let quote = null;
  let escaped = false;
  let tokenEscaped = false;
  const flush = (end) => {
    if (start >= 0 && end > start) spans.push({ start, end, escaped: tokenEscaped });
    start = -1;
    tokenEscaped = false;
  };
  for (let index = 0; index < source.length; index++) {
    const ch = source[index];
    if (escaped) {
      if (!quote) {
        if (start < 0) start = index;
        tokenEscaped = true;
      }
      escaped = false;
      continue;
    }
    if (ch === "\\") {
      escaped = true;
      continue;
    }
    if (quote) {
      if (ch === quote) quote = null;
      continue;
    }
    // A quote inside a word is an apostrophe. A quote with no closer is the
    // same: it must not swallow the rest of the step, including press=.
    if ((ch === '"' || ch === "'")
        && !(index > 0 && isWordChar(source[index - 1]))
        && matchingCloser(source, index, ch) >= 0) {
      if (start < 0) start = index;
      quote = ch;
      continue;
    }
    if (/\s/.test(ch)) {
      flush(index);
      continue;
    }
    if (start < 0) start = index;
  }
  flush(source.length);
  return spans;
}

function spanText(text, span) {
  return String(text).slice(span.start, span.end);
}

/** The `verb=value` at the start of a token, before any quoted tail. */
function leadingVerb(word) {
  const verb = String(word).match(/^([a-z][a-z0-9_-]*=\S*)/i);
  return verb ? verb[1] : null;
}

/**
 * A token that looks like a step verb but is not one. `testid=save blur=true`
 * used to become a testid whose value was the whole remainder, and preflight
 * then said the scenario was fine. Quoted and escaped matcher text is not a token.
 */
function rejectUnknownVerbs(text) {
  let afterStyle = false;
  for (const span of unquotedTokenSpans(text)) {
    const word = spanText(text, span);
    if (/^style=/i.test(word)) { afterStyle = true; continue; }
    if (span.escaped) continue;
    const verb = word.match(/^([a-z][a-z0-9_-]*)=/i);
    if (!verb) continue;
    if (KNOWN_VERBS.has(verb[1].toLowerCase())) continue;
    const shown = leadingVerb(word) || word;
    if (afterStyle) {
      throw new Error(`scenario "${text}": a style= value ends at the first space, so "${shown}" was read `
        + `as a step of its own. If it is part of the value, quote all of it: style="PROPERTY:VALUE".`);
    }
    throw new Error(`scenario "${text}": unknown step "${shown}". `
      + `A step is a matcher (text=, css=, testid=, role=) with visible, hidden, click, `
      + `click@x,y, focused or style=PROPERTY:VALUE, or press=KEY (Escape, Enter, Tab, Space, `
      + `an arrow, or one character), or wait N, or wait-for=MATCHER.`);
  }
}

/**
 * `wait 30` / `wait 30s`: hold, then photograph. Bounded because a gate that can
 * sleep forever is a hang with a friendly name; 120 s is longer than any UI ought
 * to make a person wait for the thing it is about.
 */
const WAIT_STEP = /^wait\s*=?\s*(\d+(?:\.\d+)?)\s*s(?:ec(?:onds?)?)?$|^wait\s*=?\s*(\d+(?:\.\d+)?)$/i;
const WAIT_MAX_SECONDS = 120;
/** Poll until a matcher is visible. Not a sleep: this one can fail. */
const WAIT_FOR_STEP = /^wait-for\s*=?\s*(.+)$/i;
const WAIT_FOR_SECONDS = 15;
const NO_CONSOLE_ERRORS = /^no[-_ ]?console[-_ ]?errors$/i;

/**
 * The matchers that survive a rename, and so can carry a required contract.
 *
 * `text=` reads the copy on the control, which is the one part of a control that a later
 * task is free to change: a contract written that way goes red for a reason that has
 * nothing to do with the task under test, and an implementer is then paid to chase it.
 */
const STRONG_MATCHERS = new Set(["testid", "role", "css"]);
const locatorKind = (step) => (step.kind === "wait-for" ? step.matcherKind : step.kind);

/**
 * Splits "css=.panel > .row visible" into a matcher and an assertion. The
 * assertion is the LAST word, because a CSS selector may contain spaces and
 * a label almost always does.
 */
function parseStep(raw, fallbackAssertion = "visible") {
  const text = String(raw).trim();
  if (!text) return null;
  // `-> no-console-errors` is not a step, it is the scenario asking for a quiet
  // console; parseScenario reads it off the whole line. Without this it parsed as a
  // text matcher and the scenario failed looking for a page that says
  // "no-console-errors" — so the console could be watched on an idle page, or a chain
  // of clicks could be run, never both. That is backwards: a console is most worth
  // watching while something is actually happening.
  if (NO_CONSOLE_ERRORS.test(text)) return null;
  const held = text.match(WAIT_STEP);
  if (held) {
    const seconds = Number(held[1] ?? held[2]);
    if (!(seconds > 0 && seconds <= WAIT_MAX_SECONDS)) {
      throw new Error(`scenario "${text}": wait takes 0 to ${WAIT_MAX_SECONDS} seconds, got ${seconds}`);
    }
    return { kind: "wait", value: String(seconds), assertion: "wait", seconds, at: null, raw: text };
  }
  const until = text.match(WAIT_FOR_STEP);
  if (until) {
    let body = String(until[1] || "").trim();
    // Everywhere else in this grammar the last word is the assertion, so an operator writes
    // `wait-for=css=.hearth visible` without thinking about it — and this module's own usage
    // block documented exactly that. Left inside the value it becomes the selector
    // ".hearth visible", a descendant of a <visible> element, which nothing on any page
    // matches: the step then spends its whole poll failing to find a control that is right
    // there, and reports the control as missing. Read the word the same way here.
    const tail = body.split(/\s+/);
    const last = tail.length > 1 ? tail[tail.length - 1].toLowerCase() : "";
    if (ASSERTIONS.has(last)) {
      if (last !== "visible") {
        throw new Error(`scenario "${text}": wait-for polls until something appears, so it `
          + `cannot end in "${last}". Wait for the element, then say what to do with it in `
          + `its own step: "wait-for=css=.panel -> css=.panel ${last}".`);
      }
      tail.pop();
      body = tail.join(" ");
    }
    const typed = body.match(/^(text|css|testid|role)\s*=\s*(.+)$/i);
    if (!typed) {
      throw new Error(`scenario "${text}": wait-for needs a typed matcher `
        + `(wait-for=css=.ready, wait-for=testid=hearth), not "${body}"`);
    }
    const valueSpans = unquotedTokenSpans(typed[2]);
    // `wait-for=css=#x style = opacity:1` used to validate: the spaced style became selector text.
    for (const extraSpan of valueSpans.slice(1)) {
      if (/^style(=|$)/i.test(spanText(typed[2], extraSpan))) {
        throw new Error(`scenario "${text}": wait-for takes one matcher and asserts only that it appears. `
          + `Compare a style in the next step: "wait-for=css=.panel -> css=.panel style=opacity:1".`);
      }
    }
    for (const extraSpan of valueSpans.slice(1)) {
      if (extraSpan.escaped) continue;
      const shown = leadingVerb(spanText(typed[2], extraSpan));
      if (shown) {
        throw new Error(`scenario "${text}": unknown step "${shown}". `
          + `wait-for takes one matcher. Say press= or another assertion as the next step after ->.`);
      }
    }
    return {
      kind: "wait-for",
      matcherKind: typed[1].toLowerCase(),
      value: typed[2].trim(),
      assertion: "wait-for",
      seconds: WAIT_FOR_SECONDS,
      at: null,
      raw: text,
    };
  }
  if (/^focused$/i.test(text)) {
    throw new Error(`scenario "${text}": focused needs a matcher, for example "testid=field focused"`);
  }
  // Before the last word is read as an assertion. An unknown `verb=` used to be
  // swallowed into the matcher value, so validate accepted `testid=save press=Escape`
  // as a testid whose value was the whole remainder.
  rejectUnknownVerbs(text);
  const stepSpans = unquotedTokenSpans(text);
  const lastSpan = stepSpans.length ? stepSpans[stepSpans.length - 1] : null;
  const pressSpan = [...stepSpans].reverse().find((span) =>
    !span.escaped && /^press\s*=/i.test(spanText(text, span)));
  // `style = color:red` would otherwise become a text matcher that fails at run time as a
  // missing element; say what is wrong while nothing has been paid for.
  for (const [index, span] of stepSpans.entries()) {
    const word = spanText(text, span);
    const next = stepSpans[index + 1] ? spanText(text, stepSpans[index + 1]) : "";
    if (!span.escaped && (/^style$/i.test(word) && next.startsWith("=") || /^style=$/i.test(word) && next)) {
      throw new Error(`scenario "${text}": write style=PROPERTY:VALUE as one word, with no space `
        + `around "=": "css=.lamp.red.on style=background-color:#e53935".`);
    }
  }
  // A backslash later in the value (`style=--tag:a\=b`) does not make the word a selector:
  // the step verb is the literal `style=` at its start.
  const styleSpans = stepSpans.filter((span) => /^style=/i.test(spanText(text, span)));
  if (styleSpans.length > 1) {
    throw new Error(`scenario "${text}": one style= per step. Check the second property in its `
      + `own step: "css=.lamp style=opacity:1 -> css=.lamp style=background-color:#e53935".`);
  }
  const styleSpan = styleSpans[0];
  if (styleSpan) {
    if (pressSpan) {
      throw new Error(`scenario "${text}": a step either presses a key or compares a style, not both. `
        + `Put the press in its own step after ->.`);
    }
    if (styleSpan !== lastSpan) {
      throw new Error(`scenario "${text}": style=PROPERTY:VALUE must be the last word of its step. `
        + `If the value contains a space, quote all of it: `
        + `style="background-color:rgb(229, 57, 53)". Another assertion goes in its own step after ->.`);
    }
    const style = parseStyle(text, spanText(text, styleSpan));
    const target = text.slice(0, styleSpan.start).trim();
    if (!target) {
      throw new Error(`scenario "${text}": style= needs a matcher, for example `
        + `"css=.lamp.red.on style=background-color:#e53935"`);
    }
    const targetWords = target.split(/\s+/);
    const targetLast = targetWords[targetWords.length - 1];
    if (ASSERTIONS.has(targetLast.toLowerCase()) || CLICK_AT.test(targetLast)) {
      throw new Error(`scenario "${text}": style= is the step's assertion, so "${targetLast}" `
        + `before it cannot be one too. Put "${targetLast}" in its own step after ->.`);
    }
    const typedTarget = target.match(/^(text|css|testid|role)\s*=\s*(.+)$/i);
    return {
      kind: typedTarget ? typedTarget[1].toLowerCase() : "text",
      value: typedTarget ? typedTarget[2].trim() : target,
      style,
      assertion: "style",
      at: null,
      raw: text,
    };
  }
  if (pressSpan) {
    const pressText = spanText(text, pressSpan);
    const trailingPress = pressSpan === lastSpan ? pressText.match(/^press\s*=\s*(\S+)$/i) : null;
    if (!trailingPress) {
      throw new Error(`scenario "${text}": press=KEY is its own step or the last word of one. `
        + `Write "press=Escape" or "testid=dialog press=Escape".`);
    }
    const key = canonicalKey(trailingPress[1]);
    if (!key) {
      throw new Error(`scenario "${text}": press= does not know the key "${trailingPress[1]}". `
        + `Say Escape, Enter, Tab, Space, ArrowUp, ArrowDown, ArrowLeft, ArrowRight, or one character.`);
    }
    const target = text.slice(0, pressSpan.start).trim();
    if (!target) {
      return { kind: "press", value: key.label, key, assertion: "press", at: null, raw: text };
    }
    const targetWords = target.split(/\s+/);
    const targetLast = targetWords[targetWords.length - 1].toLowerCase();
    if (ASSERTIONS.has(targetLast) || CLICK_AT.test(targetWords[targetWords.length - 1])) {
      throw new Error(`scenario "${text}": press= focuses the matcher and then sends the key. `
        + `Put a further assertion in the next step. Write "testid=dialog press=${key.label}".`);
    }
    const typedTarget = target.match(/^(text|css|testid|role)\s*=\s*(.+)$/i);
    if (!typedTarget) {
      return { kind: "text", value: target, key, assertion: "press", at: null, raw: text };
    }
    return {
      kind: typedTarget[1].toLowerCase(),
      value: typedTarget[2].trim(),
      key,
      assertion: "press",
      at: null,
      raw: text,
    };
  }
  const words = text.split(/\s+/);
  let assertion = fallbackAssertion;
  let at = null;
  let body = text;
  const last = words.length > 1 ? words[words.length - 1].toLowerCase() : "";
  const point = last.match(CLICK_AT);
  if (point) {
    const fx = Number(point[1]);
    const fy = Number(point[2]);
    if (!(fx >= 0 && fx <= 1 && fy >= 0 && fy <= 1)) {
      throw new Error(`scenario "${text}": click@x,y takes fractions of the element box `
        + `between 0 and 1, got ${point[1]},${point[2]}`);
    }
    assertion = "click";
    at = { fx, fy };
    words.pop();
    body = words.join(" ");
  } else if (words.length > 1 && ASSERTIONS.has(last)) {
    assertion = words.pop().toLowerCase();
    body = words.join(" ");
  }
  const typed = body.match(/^(text|css|testid|role)\s*=\s*(.+)$/i);
  const kind = typed ? typed[1].toLowerCase() : "text";
  const value = typed ? typed[2].trim() : body.trim();
  if (!value) return null;
  return { kind, value, assertion, at, raw: text };
}

/**
 * A scenario's steps, split on `->`. Only a style= value is protected: the quoted
 * `style="--note:'a -> b'"`, or an unquoted value up to the first space. It was split in two
 * and then refused as a property named `"content`. Other quotes do not protect anything, as
 * before, so an unbalanced quote in one step cannot swallow the `->` after it.
 */
function splitSteps(rest) {
  const source = String(rest);
  const parts = [];
  let from = 0;
  for (let index = 0; index < source.length; index++) {
    const atWord = index === 0 || /\s/.test(source[index - 1]) || source.slice(index - 2, index) === "->";
    if (atWord && /^style=/i.test(source.slice(index, index + 6))) {
      let at = index + 6;
      const quote = source[at];
      if ((quote === '"' || quote === "'") && matchingCloser(source, at, quote) >= 0) {
        at = matchingCloser(source, at, quote) + 1;
      } else {
        // An unquoted value ends at a space or at "->": `style=opacity:1->css=#b visible` is two
        // steps. A value with a literal "->" has to be quoted.
        while (at < source.length && !/\s/.test(source[at]) && source.slice(at, at + 2) !== "->") at++;
      }
      index = at - 1;
      continue;
    }
    if (source[index] === "-" && source[index + 1] === ">") {
      parts.push(source.slice(from, index).trim());
      from = index + 2;
      index++;
    }
  }
  parts.push(source.slice(from).trim());
  return parts;
}

function parseScenario(raw) {
  const sized = String(raw).match(/^(\d+)\s*[x×]\s*(\d+)\s*(mobile)?\s*:\s*(.+)$/i);
  const width = sized ? Number(sized[1]) : 1280;
  const height = sized ? Number(sized[2]) : 720;
  // Mobile emulation is opt-in. Chrome's mobile mode gives a page with no
  // <meta name="viewport"> a 980px layout viewport, so "700x400" would be
  // rendered at 980 and reported as 700 — a tester lying about what it saw.
  const mobile = Boolean(sized && sized[3]);
  let rest = (sized ? sized[4] : String(raw)).trim();

  if (NO_CONSOLE_ERRORS.test(rest)) {
    return { raw, width, height, mobile, consoleOnly: true, steps: [] };
  }

  // Tolerate the older free-form wording: "Create visible", "Create click". It parses as a
  // `text=` matcher, so a required contract written this way is refused by contractProblem
  // for naming its control by copy — this only keeps an old scenario readable, not runnable.
  const arrow = splitSteps(rest);
  const steps = [];
  const first = parseStep(arrow[0]);
  if (first) steps.push(first);
  for (const extra of arrow.slice(1)) {
    const step = parseStep(extra);
    if (step) steps.push(step);
  }
  // A whole step, not a word anywhere: `style="--note:'no-console-errors'"` is a CSS string
  // and used to switch the console check on.
  const noConsoleErrors = arrow.some((part) => NO_CONSOLE_ERRORS.test(part));
  return { raw, width, height, mobile, consoleOnly: false, steps, noConsoleErrors };
}

/** The URL the top of a stack came from, or "" when the browser did not say. */
function originOf(stackTrace) {
  const frame = stackTrace?.callFrames?.[0];
  return frame?.url || "";
}

/**
 * Whether an error belongs to something other than the page under test.
 *
 * A browser ships components that talk to each other over the extension message bus, and
 * when the other end is not listening they log to the page's console like anything else.
 * Measured: a run of a passing feature failed `no-console-errors` on
 * "Could not establish connection. Receiving end does not exist." and spent two fix rounds
 * on it — an error no change to the application could ever remove. The launch flags below
 * are the real fix; this is what keeps one that slipped through from being reported as the
 * application's. Nothing is dropped silently: what was ignored, and where it came from,
 * goes into the report.
 */
const FOREIGN_ORIGINS = ["chrome-extension://", "moz-extension://", "edge://", "chrome://",
  "devtools://"];
const FOREIGN_TEXT = [
  "could not establish connection. receiving end does not exist",
  "the message port closed before a response was received",
  "extension context invalidated",
];
function isForeign(origin, text) {
  const where = String(origin || "").toLowerCase();
  if (FOREIGN_ORIGINS.some((prefix) => where.startsWith(prefix))) return true;
  const body = String(text || "").toLowerCase();
  return FOREIGN_TEXT.some((phrase) => body.includes(phrase));
}

function findBrowser() {
  const candidates = [
    process.env.OSEER_BROWSER,
    "C:/Program Files/Google/Chrome/Application/chrome.exe",
    "C:/Program Files (x86)/Google/Chrome/Application/chrome.exe",
    "C:/Program Files/Microsoft/Edge/Application/msedge.exe",
    "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
    "/usr/bin/google-chrome",
    "/usr/bin/chromium",
    "/usr/bin/microsoft-edge",
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
    "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge",
  ].filter(Boolean);
  return candidates.find((path) => existsSync(path)) || null;
}

async function freePort() {
  return await new Promise((resolve, reject) => {
    const server = createServer();
    server.listen(0, "127.0.0.1", () => {
      const { port } = server.address();
      server.close((error) => (error ? reject(error) : resolve(port)));
    });
    server.on("error", reject);
  });
}

async function waitForCdp(port, ms) {
  const deadline = Date.now() + ms;
  let last = "";
  while (Date.now() < deadline) {
    try {
      const response = await fetch(`http://127.0.0.1:${port}/json/version`);
      if (response.ok) {
        const body = await response.json();
        if (body.webSocketDebuggerUrl) return body.webSocketDebuggerUrl;
      }
      last = await response.text();
    } catch (error) {
      last = String(error?.message || error);
    }
    await sleep(200);
  }
  throw new Error("CDP did not come up on port " + port + ": " + last);
}

async function pageWebSocket(versionWs) {
  const portMatch = versionWs.match(/:(\d+)/);
  const port = portMatch ? portMatch[1] : "9222";
  const list = await fetch(`http://127.0.0.1:${port}/json/list`).then((r) => r.json());
  const page = list.find((t) => t.type === "page" && t.webSocketDebuggerUrl) || list.find((t) => t.webSocketDebuggerUrl);
  if (!page) throw new Error("browser started but has no page target");
  return page.webSocketDebuggerUrl;
}

class Cdp {
  constructor(ws) {
    this.ws = ws;
    this.next = 0;
    this.pending = new Map();
    this.events = [];
    this.consoleErrors = [];
    this.pageErrors = [];
    /** Errors that were not the page's, kept rather than dropped silently. */
    this.foreignErrors = [];
    ws.addEventListener("message", (event) => {
      const message = JSON.parse(String(event.data));
      if (message.id && this.pending.has(message.id)) {
        const { resolve, reject } = this.pending.get(message.id);
        this.pending.delete(message.id);
        if (message.error) reject(new Error(message.error.message || JSON.stringify(message.error)));
        else resolve(message.result || {});
      } else {
        this.events.push(message);
        this.trackRequests(message);
        this.collectDiagnostics(message);
      }
    });
  }

  /**
   * Requests in flight, for the settle before step 1. Long-lived streams (an HMR event
   * source, a WebSocket) never finish, so they are not counted. A main-frame navigation
   * (a dev server reloading the page) starts the count over: the old document's requests
   * never report finishing.
   */
  trackRequests(message) {
    if (!this.inflight) this.inflight = new Map();
    const params = message.params || {};
    if (message.method === "Page.frameNavigated" && params.frame && !params.frame.parentId) {
      this.inflight.clear();
    } else if (message.method === "Network.requestWillBeSent") {
      if (params.type === "EventSource" || params.type === "WebSocket") return;
      this.inflight.set(params.requestId, Date.now());
    } else if (message.method === "Network.loadingFinished" || message.method === "Network.loadingFailed") {
      this.inflight.delete(params.requestId);
    }
  }

  /** A page that throws is a visual defect the screenshot may not show. */
  collectDiagnostics(message) {
    if (message.method === "Runtime.consoleAPICalled" && message.params?.type === "error") {
      const text = (message.params.args || [])
        .map((a) => a.value ?? a.description ?? a.unserializableValue ?? "")
        .join(" ")
        .trim();
      if (text) {
        const where = originOf(message.params.stackTrace);
        if (isForeign(where, text)) this.foreignErrors.push({ text: text.slice(0, 400), from: where });
        else this.consoleErrors.push(text.slice(0, 400));
      }
    }
    if (message.method === "Runtime.exceptionThrown") {
      const details = message.params?.exceptionDetails;
      const text = details?.exception?.description || details?.text || "";
      if (text) {
        const where = details?.url || originOf(details?.stackTrace);
        if (isForeign(where, text)) {
          this.foreignErrors.push({ text: String(text).slice(0, 400), from: where });
        } else {
          this.pageErrors.push(String(text).slice(0, 400));
        }
      }
    }
  }

  static connect(url) {
    return new Promise((resolve, reject) => {
      const ws = new WebSocket(url);
      const timer = setTimeout(() => reject(new Error("CDP websocket timeout")), 10_000);
      ws.addEventListener("open", () => {
        clearTimeout(timer);
        resolve(new Cdp(ws));
      });
      ws.addEventListener("error", (error) => {
        clearTimeout(timer);
        reject(error);
      });
    });
  }

  send(method, params = {}) {
    const id = ++this.next;
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject });
      this.ws.send(JSON.stringify({ id, method, params }));
    });
  }

  async waitEvent(name, ms = 15_000) {
    const deadline = Date.now() + ms;
    while (Date.now() < deadline) {
      const hit = this.events.find((e) => e.method === name);
      if (hit) return hit;
      await sleep(50);
    }
    throw new Error("timed out waiting for " + name);
  }

  close() {
    try {
      this.ws.close();
    } catch {
      /* ignore */
    }
  }
}

// ------------------------------------------------------------- page probing

/**
 * Runs inside the page. Returns the geometry and computed style of the element
 * a matcher selects, plus enough context for a human to see why a miss was a
 * miss. Kept as one expression so it can be sent through Runtime.evaluate.
 */
const PROBE = `(matcher) => {
  const visibleEnough = (el) => {
    const style = getComputedStyle(el);
    const rect = el.getBoundingClientRect();
    return {
      tag: el.tagName,
      id: el.id || null,
      className: String(el.className || ""),
      text: (el.innerText || el.getAttribute("aria-label") || el.getAttribute("title") || "").trim().slice(0, 200),
      display: style.display,
      visibility: style.visibility,
      opacity: Number(style.opacity),
      pointerEvents: style.pointerEvents,
      width: rect.width,
      height: rect.height,
      x: rect.x,
      y: rect.y,
    };
  };
  let element = null;
  let considered = [];
  if (matcher.kind === "css") {
    element = document.querySelector(matcher.value);
  } else if (matcher.kind === "testid") {
    element = document.querySelector('[data-testid="' + matcher.value + '"]')
      || document.querySelector('[data-test-id="' + matcher.value + '"]')
      || document.querySelector('[data-test="' + matcher.value + '"]');
  } else if (matcher.kind === "role") {
    element = document.querySelector('[role="' + matcher.value + '"]');
  } else {
    const wanted = matcher.value.toLowerCase();
    const nodes = [...document.querySelectorAll("button, a, input, select, textarea, [role], label, h1, h2, h3, p, span, div")];
    const named = nodes.filter((el) => {
      const own = (el.innerText || el.getAttribute("aria-label") || el.value || "").trim().toLowerCase();
      return own.includes(wanted);
    });
    // Prefer an interactive element, then the smallest match: a label inside a
    // wrapper should not resolve to <body>.
    const interactive = named.filter((el) => /^(BUTTON|A|INPUT|SELECT|TEXTAREA)$/.test(el.tagName) || el.getAttribute("role"));
    const pool = interactive.length ? interactive : named;
    element = pool.sort((a, b) => {
      const ra = a.getBoundingClientRect(), rb = b.getBoundingClientRect();
      return (ra.width * ra.height) - (rb.width * rb.height);
    })[0] || null;
    considered = [...document.querySelectorAll("button, a, [role=button]")]
      .map((el) => (el.innerText || el.getAttribute("aria-label") || "").trim())
      .filter(Boolean).slice(0, 40);
  }
  if (element && matcher.focus && typeof element.focus === "function") element.focus();
  // What the element is painted with, read and nothing else. The expected value is resolved
  // elsewhere, in a blank tab of the same browser: writing it onto this element (the second
  // version) changed which [style] rules matched, queued mutation records the page could see,
  // and cancelled the element's running transitions (PR #72 second review). A verifier that
  // changes what it verifies is not one. The custom properties the expected value names are
  // read here, so var() is substituted with this element's own values.
  let style = null;
  if (element && matcher.style) {
    const computed = getComputedStyle(element);
    const vars = {};
    for (const name of matcher.style.vars || []) vars[name] = computed.getPropertyValue(name).trim();
    style = {
      property: matcher.style.property,
      actual: computed.getPropertyValue(matcher.style.property).trim(),
      vars,
      base: document.baseURI,
    };
  }
  return {
    style,
    title: document.title,
    innerWidth: window.innerWidth,
    innerHeight: window.innerHeight,
    orientation: window.innerWidth >= window.innerHeight ? "landscape" : "portrait",
    found: element ? visibleEnough(element) : null,
    focused: !!(element && document.activeElement === element),
    considered,
    // Content, not its length. This was two character counts, and a counter going
    // from "0" to "1" is the same length twice — so the click that proved the page
    // worked was reported as "changed nothing in the DOM", and a correct page was
    // sent back for a paid fix round. Measured on a live run, tally-3. The lengths
    // stay in the digest because they are free and they localise a difference; the
    // two hashes are what make a same-length edit visible.
    digest: (function () {
      if (!document.body) return "0:0";
      var html = document.body.innerHTML;
      var text = document.body.innerText || "";
      var source = html + " " + text;
      var fnv = 0x811c9dc5;
      var sum = 0;
      for (var i = 0; i < source.length; i++) {
        var code = source.charCodeAt(i);
        fnv = (fnv ^ code) >>> 0;
        fnv = (fnv + ((fnv << 1) + (fnv << 4) + (fnv << 7) + (fnv << 8) + (fnv << 24))) >>> 0;
        sum = (sum + code * (i + 1)) >>> 0;
      }
      return html.length + ":" + text.length + ":" + fnv.toString(36) + ":" + sum.toString(36);
    })(),
  };
}`;

async function probe(cdp, matcher) {
  const evaluated = await cdp.send("Runtime.callFunctionOn", {
    functionDeclaration: PROBE,
    executionContextId: undefined,
    arguments: [{ value: matcher }],
    returnByValue: true,
  }).catch(async () => cdp.send("Runtime.evaluate", {
    expression: `(${PROBE})(${JSON.stringify(matcher)})`,
    returnByValue: true,
  }));
  return evaluated.result?.value || { error: "probe returned nothing", found: null };
}

/** Visibility as a user would judge it, not as the DOM tree reports it. */
function isVisible(found) {
  if (!found) return false;
  if (found.display === "none" || found.visibility === "hidden") return false;
  if (Number.isFinite(found.opacity) && found.opacity < 0.05) return false;
  if ((Number(found.width) || 0) < 2 || (Number(found.height) || 0) < 2) return false;
  return true;
}

function describeMiss(step, info) {
  if (step.kind === "text" && info?.considered?.length) {
    return `no element whose text contains "${step.value}"; the page offers: ${info.considered.join(" | ")}`;
  }
  return `no element matched ${step.kind}=${step.value}`;
}

/**
 * One file-name stem per scenario. Named by viewport, as before; a second scenario at the
 * same viewport gets `-2`, `-3`. Two scenarios at 1280x720 used to write the same
 * `1280x720.png` and `1280x720-after-click-1.png`: the later one silently replaced the
 * earlier one's evidence, and the narration (which counted every entry) and the report
 * (which counted distinct files) then disagreed about how many screenshots there were (#39).
 */
function scenarioLabels(parsed) {
  const seen = new Map();
  return parsed.map((scenario) => {
    const base = `${scenario.width}x${scenario.height}${scenario.mobile ? "-mobile" : ""}`;
    const count = (seen.get(base) || 0) + 1;
    seen.set(base, count);
    return count === 1 ? base : `${base}-${count}`;
  });
}

/** The element step 1 needs on screen, or null when step 1 does not need one. */
function firstTarget(step) {
  if (!step) return null;
  if (step.kind === "wait" || step.kind === "wait-for" || step.kind === "press") return null;
  if (step.assertion === "hidden") return null; // absence is the expected state
  // A style step judges an element that may rightly be off screen (`style=opacity:0`), so
  // it waits for the element to exist, not to be visible. Not waiting at all failed a
  // late-mounted element as missing (PR #72 review m1).
  if (step.assertion === "style") return { kind: step.kind, value: step.value, present: true };
  return { kind: step.kind, value: step.value };
}

async function readyState(cdp) {
  try {
    const answer = await cdp.send("Runtime.evaluate", { expression: "document.readyState", returnByValue: true });
    return answer.result?.value ?? null;
  } catch {
    return null; // the page is between documents (a dev server reloading it)
  }
}

async function safeProbe(cdp, matcher) {
  try {
    return await probe(cdp, matcher);
  } catch {
    return { found: null };
  }
}

/**
 * Let a freshly navigated page settle before step 1 (#38): the document complete, no
 * request in flight for half a second, and the element step 1 names on screen. All three
 * are checked together under one deadline, `--ready-seconds`, so a busy network cannot use
 * up the time the first element needs. A request older than STALE_REQUEST_MS (a long poll,
 * a streaming fetch) stops counting, and once the document is complete and the element is
 * on screen, network quiet is waited for only up to half the deadline. Nothing here fails
 * a scenario: when the deadline passes, step 1 runs anyway and reports what it finds, and
 * the result says how long the page was given.
 */
const STALE_REQUEST_MS = 5_000;

async function settle(cdp, step) {
  const started = Date.now();
  const limitMs = Math.round(readySeconds * 1000);
  const deadline = started + limitMs;
  const quietFor = 500;
  const target = firstTarget(step);
  let state = null;
  let quietSince = null;
  let networkIdle = false;
  let targetVisible = null;
  while (true) {
    state = await readyState(cdp);
    const now = Date.now();
    let busy = 0;
    for (const since of (cdp.inflight || new Map()).values()) if (now - since < STALE_REQUEST_MS) busy++;
    if (state === "complete" && busy === 0) {
      quietSince = quietSince ?? now;
    } else {
      quietSince = null;
    }
    networkIdle = quietSince !== null && now - quietSince >= quietFor;
    if (target) {
      const found = (await safeProbe(cdp, target)).found;
      targetVisible = target.present ? Boolean(found) : isVisible(found);
    }
    const targetReady = !target || targetVisible;
    const done = state === "complete" && targetReady && (networkIdle || now - started >= limitMs / 2);
    if (done || Date.now() >= deadline) break;
    await sleep(150);
  }
  return {
    ready_state: state,
    network_idle: networkIdle,
    first_target: target ? `${target.kind}=${target.value}` : null,
    // For a style step this is "present": it waits for the element, not for it to be seen.
    first_target_visible: targetVisible,
    first_target_wait: target ? (target.present ? "present" : "visible") : null,
    waited_ms: Date.now() - started,
    limit_seconds: readySeconds,
  };
}

async function shoot(cdp, outDir, name) {
  const shot = await cdp.send("Page.captureScreenshot", { format: "png" });
  const file = join(outDir, `${name}.png`);
  writeFileSync(file, Buffer.from(shot.data, "base64"));
  return file;
}

/**
 * Hold, then photograph.
 *
 * A wait never fails: there is nothing here for a page to get wrong. What it
 * produces is a screenshot taken at a moment the scenario names, so a step
 * after it can assert on a state the page reached by itself, and the role with
 * eyes is shown the frame the chapter is actually about rather than the one
 * 1.2 s after a click.
 */
async function runWait(cdp, step, outDir, label) {
  const before = await probe(cdp, { kind: "css", value: "html" });
  await sleep(Math.round(step.seconds * 1000));
  const info = await probe(cdp, { kind: "css", value: "html" });
  return {
    result: {
      matcher: `wait ${step.seconds}s`,
      assertion: "wait",
      waited_seconds: step.seconds,
      // Information, not a verdict: a page that is meant to be still after the
      // wait is not a failure, and a wait that asserted would be a hidden check.
      dom_changed: info.digest !== before.digest,
      screenshot_after: await shoot(cdp, outDir, `${label}-after-wait-${step.index}`),
      ok: true,
    },
    info,
  };
}

async function runWaitFor(cdp, step, outDir, label) {
  const matcher = { kind: step.matcherKind, value: step.value };
  const deadline = Date.now() + Math.round(step.seconds * 1000);
  let info = await probe(cdp, matcher);
  while (!isVisible(info.found) && Date.now() < deadline) {
    await sleep(200);
    info = await probe(cdp, matcher);
  }
  const visible = isVisible(info.found);
  return {
    result: {
      matcher: `wait-for ${step.matcherKind}=${step.value}`,
      assertion: "wait-for",
      waited_seconds: step.seconds,
      visible,
      element: info.found,
      screenshot_after: await shoot(cdp, outDir, `${label}-after-wait-for-${step.index}`),
      ok: visible,
      why: visible ? null : describeMiss(
        { kind: step.matcherKind, value: step.value }, info)
        + ` after waiting ${step.seconds}s`,
    },
    info,
  };
}

/**
 * The snapshot stays bounded: the whole of it is written into the context the
 * visual_qa role is given. Sixty nodes is enough for the control, its neighbours
 * and a sample of the rest; two hundred of chrome is not.
 *
 * The cap is applied after ranking, not in document order. Tree order on a real
 * page is the skip link, the banner and the navigation — never the button the
 * scenario named.
 */
const A11Y_CAP = 60;
const INTERACTIVE_ROLES = new Set(["button", "link", "textbox", "checkbox", "radio",
  "combobox", "menuitem", "tab", "switch", "slider"]);

function axString(value) {
  if (value == null) return "";
  if (typeof value === "string") return value;
  if (typeof value === "object" && value.value != null) return String(value.value);
  return "";
}

function axFlag(node, name) {
  if (node == null) return false;
  if (node[name] === true) return true;
  const props = node.properties;
  if (!Array.isArray(props)) return false;
  const wanted = String(name).toLowerCase();
  for (const prop of props) {
    if (!prop || String(prop.name || "").toLowerCase() !== wanted) continue;
    const v = prop.value;
    if (v === true) return true;
    if (v && typeof v === "object" && (v.value === true || v.value === "true")) return true;
  }
  return false;
}

function emptyBox() {
  return { x: 0, y: 0, width: 0, height: 0 };
}

function normalizeBox(raw) {
  if (!raw || typeof raw !== "object") return emptyBox();
  const x = Number(raw.x);
  const y = Number(raw.y);
  const width = Number(raw.width);
  const height = Number(raw.height);
  return {
    x: Number.isFinite(x) ? x : 0,
    y: Number.isFinite(y) ? y : 0,
    width: Number.isFinite(width) ? width : 0,
    height: Number.isFinite(height) ? height : 0,
  };
}

function boxFromQuad(quad) {
  if (!Array.isArray(quad) || quad.length < 8) return emptyBox();
  const xs = [Number(quad[0]), Number(quad[2]), Number(quad[4]), Number(quad[6])];
  const ys = [Number(quad[1]), Number(quad[3]), Number(quad[5]), Number(quad[7])];
  if (xs.some((n) => !Number.isFinite(n)) || ys.some((n) => !Number.isFinite(n))) return emptyBox();
  const x = Math.min(...xs);
  const y = Math.min(...ys);
  return { x, y, width: Math.max(...xs) - x, height: Math.max(...ys) - y };
}

function boxesOverlap(a, b) {
  if (!a || !b) return false;
  if (!(a.width > 0 && a.height > 0 && b.width > 0 && b.height > 0)) return false;
  return a.x < b.x + b.width && a.x + a.width > b.x
    && a.y < b.y + b.height && a.y + a.height > b.y;
}

function normalizeAxNode(node, index) {
  return {
    role: axString(node?.role).trim(),
    name: axString(node?.name).trim().slice(0, 80),
    focused: axFlag(node, "focused"),
    ignored: Boolean(node?.ignored),
    box: normalizeBox(node?.box),
    index,
  };
}

function publishAxNode(record) {
  return {
    role: record.role,
    name: record.name,
    focused: record.focused,
    ignored: record.ignored,
    box: record.box,
  };
}

/**
 * What the scenario is about: the matchers it named, and the box `probe` already
 * measured for each step that hit. Ranking uses these so a control two hundred
 * nodes down the AX tree still lands in the snapshot, and lands first.
 */
function targetsFrom(steps, probes) {
  const targets = [];
  for (const step of steps || []) {
    if (!step || step.kind === "wait" || step.kind === "press") continue;
    const kind = step.kind === "wait-for" ? step.matcherKind : step.kind;
    const value = step.value;
    if (!kind || value == null || String(value).trim() === "") continue;
    targets.push({
      kind,
      value: String(value),
      text: kind === "text" ? String(value) : "",
      box: null,
    });
  }
  for (const probe of probes || []) {
    if (!probe) continue;
    const kind = probe.kind || probe.matcherKind;
    if (!kind || kind === "wait" || kind === "press") continue;
    const found = probe.found && typeof probe.found === "object" ? probe.found : null;
    const box = found ? normalizeBox(found) : normalizeBox(probe.box);
    const text = found && found.text != null ? String(found.text).trim()
      : (probe.text != null ? String(probe.text).trim() : "");
    targets.push({
      kind,
      value: probe.value != null ? String(probe.value) : "",
      text,
      box: box.width > 0 && box.height > 0 ? box : null,
    });
  }
  return targets;
}

function nodeHitsTarget(record, target) {
  const hit = { box: false, name: false, role: false };
  if (!target) return hit;
  if (target.box && boxesOverlap(record.box, target.box)) hit.box = true;
  if (target.kind === "role"
      && record.role.toLowerCase() === String(target.value || "").toLowerCase()) {
    hit.role = true;
  }
  const needle = String(target.text || "").trim().toLowerCase();
  if (needle && record.name.toLowerCase().includes(needle)) hit.name = true;
  return hit;
}

/**
 * Rank, then cap. Pure: `--rank-a11y` calls this with a fixture tree and no CDP.
 *
 * Order: nodes the scenario named (box, name, or role), then interactive nodes
 * whether or not they have a name, then whatever else is named. Ignored nodes
 * stay only when they are the thing the scenario named — an aria-hidden control
 * is a finding, a hidden skip link is not. An unnamed non-interactive node is
 * dropped. Every kept node carries a box, even if it is empty.
 */
function rankA11yNodes(nodes, targets, cap = A11Y_CAP) {
  if (!Array.isArray(nodes)) return [];
  const scored = [];
  for (let i = 0; i < nodes.length; i++) {
    const record = normalizeAxNode(nodes[i], i);
    if (!record.role) continue;
    let hitsBox = false;
    let hitsName = false;
    let hitsRole = false;
    for (const target of targets || []) {
      const hit = nodeHitsTarget(record, target);
      hitsBox = hitsBox || hit.box;
      hitsName = hitsName || hit.name;
      hitsRole = hitsRole || hit.role;
    }
    const targeted = hitsBox || hitsName || hitsRole;
    if (record.ignored && !targeted) continue;
    const interactive = INTERACTIVE_ROLES.has(record.role.toLowerCase());
    if (!targeted && !interactive && !record.name) continue;
    let rank;
    if (hitsBox) rank = 0;
    else if (hitsName || hitsRole) rank = 1;
    else if (interactive) rank = 2;
    else rank = 3;
    scored.push({ record, rank, index: i });
  }
  scored.sort((a, b) => a.rank - b.rank || a.index - b.index);
  return scored.slice(0, cap).map((row) => publishAxNode(row.record));
}

async function attachBoxes(cdp, nodes) {
  const out = new Array(nodes.length);
  const batch = 25;
  for (let start = 0; start < nodes.length; start += batch) {
    const slice = nodes.slice(start, start + batch);
    const boxes = await Promise.all(slice.map(async (node) => {
      if (node?.box && typeof node.box === "object") return normalizeBox(node.box);
      const id = node?.backendDOMNodeId;
      if (id == null || id === 0) return emptyBox();
      try {
        const result = await cdp.send("DOM.getContentQuads", { backendNodeId: id });
        return boxFromQuad(result?.quads?.[0]);
      } catch {
        return emptyBox();
      }
    }));
    for (let i = 0; i < slice.length; i++) {
      const node = slice[i] || {};
      out[start + i] = {
        role: node.role,
        name: node.name,
        focused: node.focused,
        ignored: node.ignored,
        properties: node.properties,
        box: boxes[i],
      };
    }
  }
  return out;
}

async function a11ySnapshot(cdp, steps, probes) {
  await cdp.send("Accessibility.enable").catch(() => {});
  await cdp.send("DOM.enable").catch(() => {});
  await cdp.send("DOM.getDocument", { depth: 0 }).catch(() => {});
  const tree = await cdp.send("Accessibility.getFullAXTree").catch(() => null);
  const nodes = tree?.nodes;
  if (!Array.isArray(nodes)) return [];
  const withBoxes = await attachBoxes(cdp, nodes);
  return rankA11yNodes(withBoxes, targetsFrom(steps, probes));
}

function rankA11yOffline() {
  const treePath = opt("--tree");
  if (!treePath) {
    console.log(JSON.stringify({
      ok: false,
      code: "a11y_rank_invalid",
      message: "--rank-a11y needs --tree FILE (the AX nodes to rank, no browser)",
    }));
    process.exit(2);
  }
  let raw;
  try {
    raw = JSON.parse(readFileSync(treePath, "utf8"));
  } catch (error) {
    console.log(JSON.stringify({
      ok: false,
      code: "a11y_rank_invalid",
      message: String(error?.message || error),
    }));
    process.exit(2);
  }
  const loaded = Array.isArray(raw)
    ? { nodes: raw, probes: [] }
    : {
      nodes: Array.isArray(raw?.nodes) ? raw.nodes : [],
      probes: Array.isArray(raw?.probes) ? raw.probes : [],
    };
  let steps = [];
  try {
    steps = scenarios.map(parseScenario).flatMap((s) => s.steps || []);
  } catch (error) {
    console.log(JSON.stringify({
      ok: false,
      code: "a11y_rank_invalid",
      message: String(error?.message || error),
    }));
    process.exit(2);
  }
  const a11y = rankA11yNodes(loaded.nodes, targetsFrom(steps, loaded.probes));
  console.log(JSON.stringify({ ok: true, code: "a11y_ranked", a11y, cap: A11Y_CAP }));
  process.exit(0);
}

async function dispatchKey(cdp, key) {
  const common = {
    key: key.key,
    code: key.code || "",
    windowsVirtualKeyCode: key.windowsVirtualKeyCode || 0,
    nativeVirtualKeyCode: key.nativeVirtualKeyCode || key.windowsVirtualKeyCode || 0,
  };
  const down = { type: "keyDown", ...common };
  if (key.text != null) {
    down.text = key.text;
    down.unmodifiedText = key.text;
  }
  await cdp.send("Input.dispatchKeyEvent", down);
  await cdp.send("Input.dispatchKeyEvent", { type: "keyUp", ...common });
}

async function runPress(cdp, step, outDir, label) {
  await dispatchKey(cdp, step.key);
  const info = await probe(cdp, { kind: "css", value: "html" });
  return {
    result: {
      matcher: `press=${step.key.label}`,
      assertion: "press",
      pressed: step.key.label,
      ok: true,
      screenshot_after: await shoot(cdp, outDir, `${label}-after-press-${step.index}`),
    },
    info,
  };
}

async function runStep(cdp, step, outDir, label) {
  if (step.kind === "wait") return await runWait(cdp, step, outDir, label);
  if (step.kind === "wait-for") return await runWaitFor(cdp, step, outDir, label);
  if (step.kind === "press") return await runPress(cdp, step, outDir, label);
  const info = await probe(cdp, { kind: step.kind, value: step.value });
  const found = info.found;
  const visible = isVisible(found);
  const result = {
    matcher: `${step.kind}=${step.value}`,
    assertion: step.assertion,
    visible,
    element: found,
    ok: false,
  };
  if (step.assertion === "hidden") {
    result.ok = !visible;
    if (!result.ok) result.why = `${step.kind}=${step.value} was expected to be hidden but is visible`;
    return { result, info };
  }
  if (step.assertion === "style") {
    // A fresh probe that also reads the style; the plain one above only located the element.
    const styled = await probe(cdp, {
      kind: step.kind, value: step.value,
      style: { property: step.style.property, vars: varNames(step.style.expected) },
    });
    const read = styled.style;
    result.style = { property: step.style.property, expected: step.style.expected };
    if (!styled.found || !read) {
      result.why = describeMiss(step, styled);
      return { result, info: styled };
    }
    result.style.actual = read.actual;
    const substituted = substituteVars(step.style.expected, (name) => read.vars?.[name] || "");
    if (substituted.error) {
      result.why = substituted.error === "undefined_variable"
        ? `${step.kind}=${step.value} does not define ${substituted.name}, so "${step.style.expected}" would `
          + `fall back to a default and match by accident. Give var() a fallback or name a defined variable.`
        : `"${step.style.expected}" has an unbalanced quote or parenthesis.`;
      return { result, info: styled };
    }
    const value = substituted.value;
    if (value !== step.style.expected) result.style.substituted = value;
    const relative = contextProblem(step.style.property, value);
    if (relative) {
      result.why = `"${step.style.expected}" becomes "${value}" on ${step.kind}=${step.value}, and ${relative}, `
        + `so it cannot be compared without changing the page. Write the computed value: ${read.actual || "(empty)"}.`;
      return { result, info: styled };
    }
    const answer = cdp.resolver
      ? await resolveExpected(cdp.resolver, step.style.property, value, read.base)
      : { accepted: false, unavailable: true };
    result.style.resolved = answer.resolved ?? null;
    if (answer.unavailable) {
      result.why = "no tab was open to resolve the expected value";
    } else if (!answer.accepted) {
      result.why = value !== step.style.expected
        ? `"${step.style.expected}" becomes "${value}" on ${step.kind}=${step.value}, which is not a value of `
          + `${step.style.property}: the browser would ignore it and keep a default, so it cannot be expected.`
        : `the page does not accept "${step.style.expected}" as a value of ${step.style.property}, `
          + `so there is nothing to compare it with. Write it the way CSS would.`;
    } else if (!answer.resolved) {
      // Two empty strings are not a match: the property says nothing for this value.
      result.why = `${step.style.property} computes to nothing for "${step.style.expected}", so there is `
        + `nothing to compare. Check a longhand (border-top-color, not border).`;
    } else {
      // Both strings are the browser's own serialization, so they are compared as they are.
      // Lowercasing let url(/logo.svg) pass for url(/Logo.svg) and a custom property `foo`
      // pass for `Foo`; whatever CSS treats as case-insensitive is already normalized.
      result.ok = read.actual === answer.resolved;
      if (!result.ok) {
        result.why = `${step.kind}=${step.value} has ${step.style.property} ${read.actual || "(empty)"}, `
          + `expected ${step.style.expected}`
          + (answer.resolved !== step.style.expected ? ` (${answer.resolved} on a plain element)` : "");
      }
    }
    return { result, info: styled };
  }
  if (step.assertion === "focused") {
    result.focused = !!info.focused;
    result.ok = !!info.focused;
    if (!result.ok) {
      result.why = found
        ? `${step.kind}=${step.value} is not document.activeElement`
        : describeMiss(step, info);
    }
    return { result, info };
  }
  if (!visible) {
    result.why = found
      ? `matched an element that is not visible: display=${found.display} visibility=${found.visibility} `
        + `opacity=${found.opacity} size=${Math.round(found.width)}x${Math.round(found.height)}`
      : describeMiss(step, info);
    return { result, info };
  }
  if (step.assertion === "press") {
    let focusedInfo = info;
    if (!info.focused) {
      focusedInfo = await probe(cdp, { kind: step.kind, value: step.value, focus: true });
    }
    if (!focusedInfo.focused) {
      result.why = `${step.kind}=${step.value} could not take focus before press=${step.key.label}`;
      return { result, info: focusedInfo };
    }
    await dispatchKey(cdp, step.key);
    result.pressed = step.key.label;
    result.ok = true;
    result.screenshot_after = await shoot(cdp, outDir, `${label}-after-press-${step.index}`);
    return { result, info: focusedInfo };
  }
  if (step.assertion !== "click") {
    result.ok = true;
    return { result, info };
  }

  const before = info.digest;
  const fx = step.at ? step.at.fx : 0.5;
  const fy = step.at ? step.at.fy : 0.5;
  const x = Math.round((found.x || 0) + (found.width || 0) * fx);
  const y = Math.round((found.y || 0) + (found.height || 0) * fy);
  await cdp.send("Input.dispatchMouseEvent", { type: "mouseMoved", x, y });
  await cdp.send("Input.dispatchMouseEvent", { type: "mousePressed", x, y, button: "left", clickCount: 1 });
  await cdp.send("Input.dispatchMouseEvent", { type: "mouseReleased", x, y, button: "left", clickCount: 1 });
  await sleep(1200);
  const after = await probe(cdp, { kind: step.kind, value: step.value });
  result.clicked_at = { x, y };
  // Per step, not per scenario. A chain of clicks used to write every one of them to the
  // same `-after-click` file, so only the last survived — and the model with eyes was then
  // shown images that did not contain what it was asked to judge. It said so, twice, and the
  // run went green anyway. A screenshot that silently replaces another is worse than none.
  result.screenshot_after = await shoot(cdp, outDir, `${label}-after-click-${step.index}`);
  result.dom_changed = after.digest !== before;
  result.ok = result.dom_changed;
  if (!result.ok) {
    result.why = `clicking ${step.kind}=${step.value} at ${x},${y} changed nothing in the DOM. `
      + `Either the control is inert, or the effect is not observable here — if it is not, say what to look `
      + `for with "-> css=... visible" instead of relying on the click alone.`;
  }
  return { result, info: after };
}

async function runScenario(cdp, scenario, outDir, targetUrl, label) {
  await cdp.send("Emulation.setDeviceMetricsOverride", {
    width: scenario.width,
    height: scenario.height,
    deviceScaleFactor: 1,
    mobile: scenario.mobile,
    screenWidth: scenario.width,
    screenHeight: scenario.height,
  });
  cdp.events = [];
  cdp.consoleErrors = [];
  cdp.foreignErrors = [];
  cdp.pageErrors = [];
  cdp.inflight = new Map();
  await cdp.send("Page.navigate", { url: targetUrl });
  try {
    await cdp.waitEvent("Page.loadEventFired", 20_000);
  } catch {
    /* a SPA may never fire it; the probe below still decides */
  }
  await sleep(800);
  // Before the first screenshot as well as before step 1: the frame the role with eyes
  // is shown first should be the app, not the dev server's half-loaded page (#38).
  const settled = await settle(cdp, scenario.steps[0]);

  const screenshot = await shoot(cdp, outDir, label);

  // What the CSS actually saw. A page without <meta name="viewport"> lays out
  // at 980px under mobile emulation, so a scenario written as 700x400 would be
  // judged at 980 and still reported as 700. Say so instead of guessing.
  const measured = await probe(cdp, { kind: "css", value: "html" });
  const effective = { width: measured.innerWidth, height: measured.innerHeight };
  const drift = Math.abs((effective.width || 0) - scenario.width);
  const viewportHonoured = drift <= 20;

  const steps = [];
  const probes = [];
  let page = null;
  if (viewportHonoured) {
    for (const [position, step] of scenario.steps.entries()) {
      const { result, info } = await runStep(cdp, { ...step, index: position + 1 }, outDir, label);
      if (position === 0 && !result.ok && result.why && settled.first_target_visible === false) {
        result.why += ` (the page was given ${readySeconds}s to settle before this step)`;
      }
      page = page || info;
      steps.push(result);
      if (info && step.kind !== "wait" && step.kind !== "press") {
        const kind = step.kind === "wait-for" ? step.matcherKind : step.kind;
        probes.push({ kind, value: step.value, found: info.found || null });
      }
      if (!result.ok) break; // a later step's meaning depends on the earlier one holding
    }
  }

  const consoleErrors = [...cdp.pageErrors, ...cdp.consoleErrors];
  const requireQuietConsole = scenario.consoleOnly || scenario.noConsoleErrors;
  const stepsOk = steps.length > 0 && steps.every((s) => s.ok);
  const consoleOk = !requireQuietConsole || consoleErrors.length === 0;
  const ok = viewportHonoured && (scenario.consoleOnly ? true : stepsOk) && consoleOk;

  let why = null;
  if (!viewportHonoured) {
    why = `asked for a ${scenario.width}px viewport but the page laid out at ${effective.width}px, `
      + `so nothing here was tested at the width the scenario names. `
      + (scenario.mobile
        ? `Mobile emulation gives a page without <meta name="viewport"> a 980px layout viewport — `
          + `drop the "mobile" keyword, or add the meta tag to the page.`
        : `Check for a <meta name="viewport"> that pins a fixed width.`);
  } else if (!ok) {
    if (!consoleOk) {
      why = `the page logged ${consoleErrors.length} console error(s): ${consoleErrors[0]}`;
    } else {
      why = steps.find((s) => !s.ok)?.why || "no assertion was made";
    }
  }

  return {
    raw: scenario.raw,
    viewport: { width: scenario.width, height: scenario.height, mobile: scenario.mobile },
    viewport_effective: effective,
    viewport_honoured: viewportHonoured,
    ok,
    settle: settled,
    screenshot,
    steps,
    console_errors: consoleErrors,
    ignored_console_errors: cdp.foreignErrors,
    console_checked: requireQuietConsole,
    a11y: await a11ySnapshot(cdp, scenario.steps, probes),
    page: page ? { title: page.title, innerWidth: page.innerWidth, innerHeight: page.innerHeight, orientation: page.orientation } : null,
    why,
  };
}

/**
 * What is wrong with these scenarios, or null when they are sayable.
 *
 * Pure, and deliberately separate from running them: this is the whole of what preflight
 * can know without a browser, and it is exactly what `--validate-only` returns.
 */
function contractProblem(list) {
  if (list.length === 0) return "no scenarios given";
  let parsed;
  try {
    parsed = list.map(parseScenario);
  } catch (badGrammar) {
    // A scenario the grammar refuses used to throw out of main() before the report
    // existed, and Overseer then reported "adapter wrote no visual-qa.json (is node and
    // Edge/Chrome installed?)" — sending an operator to check their browser over a typo.
    return String(badGrammar?.message || badGrammar);
  }
  // `no-console-errors` is an assertion wherever it appears, not only when it is the whole
  // scenario. Both guards below used to test `consoleOnly`, which parseScenario sets only for
  // a scenario that is *nothing but* the console check — so `wait 8 -> no-console-errors` was
  // refused while the bare `no-console-errors` was accepted, and adding a pause turned a valid
  // scenario invalid. It was never a grammar problem: `requireQuietConsole` below already
  // honours `noConsoleErrors`, so the runtime would have judged it correctly all along.
  // Measured on run torch-1, which paid for a green implementer and a green independent review
  // and then threw both away over this.
  const asserts = (s) => s.consoleOnly || s.noConsoleErrors;
  const empty = parsed.find((s) => !asserts(s) && s.steps.length === 0);
  if (empty) {
    return `scenario "${empty.raw}" states no assertion. Use "WxH: text=Label visible", `
      + `"WxH: css=SELECTOR visible", "WxH: testid=ID click", "WxH: testid=field focused", `
      + `"WxH: css=.lamp style=background-color:#e53935", "WxH: press=Escape" or `
      + `"WxH: no-console-errors".`;
  }
  const onlyWaiting = parsed.find((s) => !asserts(s) && s.steps.length > 0
    && s.steps.every((step) => step.kind === "wait"));
  if (onlyWaiting) {
    return `scenario "${onlyWaiting.raw}" only waits. A wait produces a screenshot; it does not `
      + `assert anything, so a scenario made of waits passes without testing the page. `
      + `Say what should be true once the wait is over: "... -> css=SELECTOR visible".`;
  }
  // Asked per scenario, not per contract. A contract whose first line carries a `testid=`
  // says nothing about the fragility of its second, and the interesting case is exactly the
  // mixed one: the strong scenarios make the file look rigorous while the weak neighbour is
  // the one that will go red after somebody renames a label.
  // A target-less press names no control, so it neither anchors a contract nor
  // needs an anchor. `press=Escape -> text=Closed visible` still does: the text
  // step looks at copy and the press does not count as a testid/css/role.
  const byCopy = parsed.find((s) => s.steps.some((step) => step.kind !== "wait" && step.kind !== "press")
    && !s.steps.some((step) => STRONG_MATCHERS.has(locatorKind(step))));
  if (byCopy) {
    return `scenario "${byCopy.raw}" names what it looks at only by the copy on it. `
      + `The words on a control are the part of it a later task is free to change, so this `
      + `check will go red for a reason that has nothing to do with the task. Put `
      + `data-testid on the control and say "testid=save-button", or name it with "role=" `
      + `or "css=". A scenario that is only "no-console-errors" needs no locator, and a `
      + `"text=" step is fine alongside one that is anchored.`;
  }
  return null;
}

async function main() {
  const problem = contractProblem(scenarios);
  if (problem) fail("visual_qa_unavailable", problem);
  const parsed = scenarios.map(parseScenario);
  const labels = scenarioLabels(parsed);

  const debugPort = await freePort();
  // Outside --out on purpose: Chrome writes megabytes of its own state into a profile
  // directory, and a run's evidence folder should hold evidence, not an Edge avatar.
  const profileDir = mkdtempSync(join(tmpdir(), "oseer-visual-qa-"));

  const child = spawn(
    browser,
    [
      "--headless=new",
      "--disable-gpu",
      "--no-first-run",
      "--no-default-browser-check",
      // A browser's own bundled components log to the page's console when their message
      // bus has no listener, and `no-console-errors` then fails a page that did nothing
      // wrong. Turning them off is the fix; isForeign() is the net under it.
      "--disable-extensions",
      "--disable-component-extensions-with-background-pages",
      "--disable-background-networking",
      "--disable-sync",
      "--disable-default-apps",
      `--remote-debugging-port=${debugPort}`,
      `--user-data-dir=${profileDir}`,
      "about:blank",
    ],
    // Its own process group on POSIX, so stopping it reaches the renderers it forked too.
    { stdio: ["ignore", "pipe", "pipe"], detached: process.platform !== "win32" }
  );

  // `process.exit` skips `finally`, and a signal from the controller (a stage timeout)
  // skips it too. Both used to leave a headless Chrome tree and its /tmp profile behind
  // after every run (#44), so the browser is stopped on every way out of this process.
  const stopOnSignal = (signal) => {
    stopBrowserNow(child, profileDir);
    process.exit(signal === "SIGINT" ? 130 : 143);
  };
  process.once("SIGTERM", stopOnSignal);
  process.once("SIGINT", stopOnSignal);

  let stderr = "";
  child.stderr.on("data", (chunk) => {
    stderr += chunk.toString();
    if (stderr.length > 8000) stderr = stderr.slice(-4000);
  });

  let exitCode = 2;
  let failure = null;
  let report = null;
  try {
    const wsUrl = await waitForCdp(debugPort, cdpTimeoutMs());
    const pageWs = await pageWebSocket(wsUrl);
    const cdp = await Cdp.connect(pageWs);
    await cdp.send("Page.enable");
    await cdp.send("Runtime.enable");
    await cdp.send("Network.enable").catch(() => {});
    await cdp.send("Log.enable").catch(() => {});
    await cdp.send("Accessibility.enable").catch(() => {});
    await cdp.send("DOM.enable").catch(() => {});
    if (parsed.some((scenario) => scenario.steps.some((step) => step.assertion === "style"))) {
      cdp.resolver = await openResolver(wsUrl);
    }
    const results = [];
    for (const [position, scenario] of parsed.entries()) {
      results.push(await runScenario(cdp, scenario, outDir, url, labels[position]));
    }
    cdp.resolver?.close();
    cdp.close();
    const ok = results.every((row) => row.ok);
    report = {
      ok,
      code: ok ? "passed" : "visual_qa_failed",
      url,
      browser,
      scenarios: results,
    };
    writeFileSync(join(outDir, "visual-qa.json"), JSON.stringify(report, null, "\t") + "\n");
    exitCode = ok ? 0 : 1;
  } catch (error) {
    failure = error;
  } finally {
    await stopBrowser(child, profileDir);
    process.removeListener("SIGTERM", stopOnSignal);
    process.removeListener("SIGINT", stopOnSignal);
  }
  if (failure) {
    fail("visual_qa_unavailable", String(failure?.message || failure), { stderr_tail: stderr.slice(-1500) });
  }
  console.log(JSON.stringify(report));
  process.exit(exitCode);
}

/** How long to wait for the browser's DevTools endpoint; overridable for tests only. */
function cdpTimeoutMs() {
  const value = Number(process.env.OSEER_VISUAL_QA_CDP_TIMEOUT_MS);
  return Number.isFinite(value) && value > 0 ? value : 20_000;
}

/**
 * Stop the browser and everything it started, then remove its temporary profile.
 *
 * SIGTERM to the browser alone was not enough on Windows, where killing a parent leaves
 * its renderer and GPU children running; `taskkill /T` takes the whole tree. The profile
 * is removed only after the browser has exited, because a live Chrome holds locks in it.
 */
async function stopBrowser(child, profileDir) {
  if (child.exitCode === null && child.signalCode === null) {
    const exited = new Promise((resolve) => child.once("exit", resolve));
    killTree(child, "SIGTERM");
    const settled = await Promise.race([exited.then(() => true), sleep(5_000).then(() => false)]);
    if (!settled) {
      killTree(child, "SIGKILL");
      await Promise.race([exited, sleep(2_000)]);
    }
  }
  removeProfile(profileDir);
}

/** The synchronous variant for a signal handler, which cannot wait on an event. */
function stopBrowserNow(child, profileDir) {
  if (child.exitCode === null && child.signalCode === null) killTree(child, "SIGKILL");
  removeProfile(profileDir);
}

function killTree(child, signal) {
  if (process.platform === "win32" && child.pid) {
    const killed = spawnSync("taskkill", ["/PID", String(child.pid), "/T", "/F"], { stdio: "ignore", windowsHide: true });
    if (!killed.error && killed.status === 0) return;
    // taskkill missing from PATH or refused: at least stop the browser process itself.
    try {
      child.kill(signal);
    } catch {
      /* already gone */
    }
    return;
  }
  try {
    if (child.pid) process.kill(-child.pid, signal);
    else child.kill(signal);
  } catch {
    try {
      child.kill(signal);
    } catch {
      /* already gone */
    }
  }
}

function removeProfile(profileDir) {
  try {
    rmSync(profileDir, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
  } catch {
    /* best effort: the directory is under the OS temp folder */
  }
}

if (validateOnly) {
  // No browser, no output directory, no page. A distinct code, because "your contract does
  // not say anything" and "this machine has no browser" send an operator to different places.
  const problem = contractProblem(scenarios);
  const report = problem
    ? { ok: false, code: "visual_qa_contract_invalid", message: problem }
    : {
      ok: true,
      code: "scenarios_valid",
      scenarios: scenarios.length,
      // What the grammar made of each scenario. Validation alone accepted
      // `text=Don't Save press=Escape` while parsing it as a visible label
      // that included the press token.
      parsed: scenarios.map(parseScenario).map(describeParsed),
    };
  console.log(JSON.stringify(report));
  process.exit(problem ? 2 : 0);
}

/** The fields a caller can assert without a browser: kind, value, assertion, key. */
function describeParsed(scenario) {
  return {
    raw: scenario.raw,
    console: Boolean(scenario.consoleOnly || scenario.noConsoleErrors),
    steps: (scenario.steps || []).map((step) => {
      const view = { kind: step.kind, assertion: step.assertion };
      if (step.value != null) view.value = step.value;
      if (step.matcherKind) view.matcher = step.matcherKind;
      if (step.key) view.key = step.key.label;
      if (step.style) view.style = { property: step.style.property, expected: step.style.expected };
      return view;
    }),
  };
}

if (rankOnly) rankA11yOffline();

await main();
