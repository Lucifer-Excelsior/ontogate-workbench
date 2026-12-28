// SPDX-License-Identifier: Apache-2.0

const RTL_STRONG_CHAR_RE = /[\u0590-\u08FF\uFB1D-\uFDFD\uFE70-\uFEFC]/;
const STRONG_LETTER_RE = /\p{L}/u;

/**
 * Detect whether a label's first strong directional character is RTL (Arabic, Hebrew, etc.),
 * skipping leading whitespace, digits, quotes, punctuation, symbols, and combining marks.
 */
export function hasStrongRtlLead(text: string): boolean {
  for (const ch of text) {
    if (ch === "\u200F" || ch === "\u061C") return true;
    if (ch === "\u200E") return false;
    if (STRONG_LETTER_RE.test(ch)) {
      return RTL_STRONG_CHAR_RE.test(ch);
    }
  }
  return false;
}

/**
 * Estimate visual character advance units relative to a lowercase Latin glyph (~1.0 unit).
 * Wide CJK ideographs, Hangul, fullwidth forms, and symbol/emoji glyphs count as ~1.95 units
 * so SVG label pills and bounded text columns never clip dense CJK or mixed-script strings.
 */
export function charVisualUnit(ch: string): number {
  const cp = ch.codePointAt(0) ?? 0;
  if (cp > 0x2e7f || (cp >= 0x2600 && cp <= 0x27bf)) return 1.95;
  if (cp >= 0x41 && cp <= 0x5a) return 1.1;
  return 1.0;
}

export function visualCharUnits(text: string): number {
  let units = 0;
  for (const ch of text) {
    units += charVisualUnit(ch);
  }
  return units;
}

export function truncateByVisualUnits(text: string, maxUnits = 22): string {
  const clean = text.trim();
  if (visualCharUnits(clean) <= maxUnits) return clean;
  const budget = Math.max(1, maxUnits - 1);
  let acc = "";
  let units = 0;
  for (const ch of clean) {
    const w = charVisualUnit(ch);
    if (units + w > budget) break;
    acc += ch;
    units += w;
  }
  const nextChar = clean.slice(acc.length)[0] ?? "";
  if (/[\s\-_]/.test(nextChar) || /\s$/.test(acc)) {
    const trimmed = acc.trimEnd().replace(/[,:;]+$/, "");
    if (trimmed.length > 0) {
      return `${trimmed}…`;
    }
  }
  const spaceBreak = Math.max(acc.lastIndexOf(" "), acc.lastIndexOf("-"), acc.lastIndexOf("_"));
  if (spaceBreak > 0 && visualCharUnits(acc.slice(0, spaceBreak)) >= 8) {
    return `${acc.slice(0, spaceBreak).replace(/[,:;]+$/, "")}…`;
  }
  return `${acc.trimEnd()}…`;
}

export function sanitizeExportSvgTitle(title: string): string {
  return title.replace(/\s*—\s*click to inspect\b.*$/i, "").trim();
}

export const truncateVisualUnits = truncateByVisualUnits;

export function middleElideVisualUnits(text: string, maxUnits: number): string {
  if (visualCharUnits(text) <= maxUnits) return text;
  const chars = Array.from(text);
  if (maxUnits <= 3) {
    return `${chars[0] ?? ""}…`;
  }
  const available = Math.max(1, maxUnits - 1.1);
  if (/\s/.test(text)) {
    const headTarget = Math.max(2, available * 0.52);
    let headCount = 0;
    let headUnits = 0;
    while (headCount < chars.length) {
      const w = charVisualUnit(chars[headCount]);
      if (headUnits + w > headTarget) break;
      headUnits += w;
      headCount += 1;
    }
    if (
      headCount > 0 &&
      headCount < chars.length &&
      !/\s/.test(chars[headCount - 1]) &&
      !/\s/.test(chars[headCount])
    ) {
      let spaceIdx = headCount - 1;
      while (spaceIdx > 0 && !/\s/.test(chars[spaceIdx])) spaceIdx -= 1;
      if (spaceIdx > 0 && /\s/.test(chars[spaceIdx])) {
        const snapped = chars.slice(0, spaceIdx).join("").trimEnd();
        if (visualCharUnits(snapped) >= 3) {
          headCount = Array.from(snapped).length;
        }
      }
    }
    const head = chars.slice(0, headCount).join("").trimEnd();
    headUnits = visualCharUnits(head);
    headCount = Array.from(head).length;

    const tailBudget = Math.max(2, available - headUnits);
    let tailStart = chars.length;
    let tailUnits = 0;
    while (tailStart > headCount) {
      const w = charVisualUnit(chars[tailStart - 1]);
      if (tailUnits + w > tailBudget) break;
      tailUnits += w;
      tailStart -= 1;
    }
    if (
      tailStart > headCount &&
      tailStart < chars.length &&
      !/\s/.test(chars[tailStart - 1]) &&
      !/\s/.test(chars[tailStart])
    ) {
      let spaceIdx = tailStart;
      while (spaceIdx < chars.length && !/\s/.test(chars[spaceIdx])) spaceIdx += 1;
      if (spaceIdx < chars.length - 1 && /\s/.test(chars[spaceIdx])) {
        const snapped = chars.slice(spaceIdx + 1).join("").trimStart();
        if (visualCharUnits(snapped) >= 3) {
          tailStart = chars.length - Array.from(snapped).length;
        }
      }
    }
    const tail = chars.slice(tailStart).join("").trimStart();
    if (head.length > 0 && tail.length > 0) {
      return `${head}…${tail}`;
    }
  }
  const tailTarget = Math.max(2, available * 0.48);
  let tail = "";
  let tailUnits = 0;
  let tailCount = 0;
  for (let i = chars.length - 1; i >= 0; i -= 1) {
    const w = charVisualUnit(chars[i]);
    if (tailUnits + w > tailTarget) break;
    tail = chars[i] + tail;
    tailUnits += w;
    tailCount += 1;
  }
  const headBudget = Math.max(1, available - tailUnits);
  let head = "";
  let headUnits = 0;
  const headLimit = chars.length - tailCount;
  for (let i = 0; i < headLimit; i += 1) {
    const w = charVisualUnit(chars[i]);
    if (headUnits + w > headBudget) break;
    head += chars[i];
    headUnits += w;
  }
  return `${head}…${tail}`;
}
