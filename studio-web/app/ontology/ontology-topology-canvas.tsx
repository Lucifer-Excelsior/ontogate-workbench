// SPDX-License-Identifier: Apache-2.0
"use client";

import { ReactNode, useMemo, useRef } from "react";
import { humanizeEnum } from "../lib/platform-api";
import {
  hasStrongRtlLead,
  sanitizeExportSvgTitle,
  truncateByVisualUnits,
  truncateVisualUnits,
  visualCharUnits,
} from "../lib/svg-text-metrics";

export { hasStrongRtlLead, sanitizeExportSvgTitle, truncateByVisualUnits, truncateVisualUnits, visualCharUnits };

export type GraphNode = {
  id: string;
  label: string;
  kind: string;
  statementCount: number;
};

export type GraphEdge = {
  id: string;
  source: string;
  target: string;
  predicate: string;
  label: string;
};

export type OntologyGraph = {
  nodes: GraphNode[];
  edges: GraphEdge[];
  totalNodeCount: number;
  totalEdgeCount: number;
};

export type OntologyNeighborhood = {
  focusIri: string;
  depth: number;
  nodes: GraphNode[];
  edges: GraphEdge[];
  truncated?: boolean;
};

const RDFS_SUBCLASS = "http://www.w3.org/2000/01/rdf-schema#subClassOf";
const RDFS_DOMAIN = "http://www.w3.org/2000/01/rdf-schema#domain";
const RDFS_RANGE = "http://www.w3.org/2000/01/rdf-schema#range";
const RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type";

function shortIri(iri: string): string {
  const parts = iri.split(/[\/#]/);
  return parts.at(-1) || iri;
}

export function hexagonPoints(cx: number, cy: number, radius: number): string {
  const pts: string[] = [];
  for (let i = 0; i < 6; i += 1) {
    const angle = (Math.PI / 3) * i - Math.PI / 6;
    pts.push(`${(cx + radius * Math.cos(angle)).toFixed(1)},${(cy + radius * Math.sin(angle)).toFixed(1)}`);
  }
  return pts.join(" ");
}

function edgeStrokeStyle(predicate: string, label?: string): {
  strokeWidth: string;
  strokeDasharray?: string;
} {
  const normPred = predicate.trim();
  const normLabel = (label || "").trim();
  if (
    normPred === RDFS_SUBCLASS ||
    /(?:^|[:#/])subClassOf$/i.test(normPred) ||
    normLabel === "subClassOf"
  ) {
    return { strokeWidth: "1.6" };
  }
  if (
    normPred === RDF_TYPE ||
    /(?:^|[:#/])type$/i.test(normPred) ||
    normLabel === "type" ||
    normLabel === "rdf:type"
  ) {
    return { strokeWidth: "1.35", strokeDasharray: "4 3" };
  }
  if (
    normPred === RDFS_DOMAIN ||
    normPred === RDFS_RANGE ||
    /(?:^|[:#/])(?:domain|range)$/i.test(normPred) ||
    normLabel === "domain" ||
    normLabel === "range"
  ) {
    return { strokeWidth: "1.35", strokeDasharray: "6 2" };
  }
  return { strokeWidth: "1.2" };
}

type OntologyTopologyCanvasProps = {
  graph: OntologyGraph | null;
  neighborhood: OntologyNeighborhood | null;
  focusNeighborhood: boolean;
  onToggleFocusNeighborhood: () => void;
  inspectedEntityIri: string | null;
  allEntitiesTotal: number;
  annotationPropertyCount: number;
  showAnnotationProps: boolean;
  onShowAnnotationPropsChange: (show: boolean) => void;
  revision?: string;
  onInspectNode: (iri: string, kind: string, autoScroll?: boolean) => void;
  children?: ReactNode;
};

export function OntologyTopologyCanvas({
  graph,
  neighborhood,
  focusNeighborhood,
  onToggleFocusNeighborhood,
  inspectedEntityIri,
  allEntitiesTotal,
  annotationPropertyCount,
  showAnnotationProps,
  onShowAnnotationPropsChange,
  revision,
  onInspectNode,
  children,
}: OntologyTopologyCanvasProps) {
  const svgRef = useRef<SVGSVGElement | null>(null);

  const activeTopologySource = useMemo(() => {
    if (
      focusNeighborhood &&
      inspectedEntityIri &&
      neighborhood &&
      neighborhood.focusIri === inspectedEntityIri &&
      neighborhood.nodes.length > 0
    ) {
      return {
        isFocused: true,
        focusIri: neighborhood.focusIri,
        nodes: neighborhood.nodes,
        edges: neighborhood.edges,
      };
    }
    return {
      isFocused: false,
      focusIri: "",
      nodes: graph?.nodes ?? [],
      edges: graph?.edges ?? [],
    };
  }, [focusNeighborhood, inspectedEntityIri, neighborhood, graph]);

  // Publication-grade SVG topology layout (viewBox 760x420, visual-unit CJK/Latin pills, collision-free layout)
  const svgNodes = useMemo(() => {
    const allNodes = activeTopologySource.nodes;
    const allEdges = activeTopologySource.edges;
    if (allNodes.length === 0) return [];

    type PositionedNode = GraphNode & {
      dense: boolean;
      x: number;
      y: number;
      labelText: string;
      pillW: number;
    };

    const computeLabelAndWidth = (node: GraphNode, dense: boolean) => {
      const raw = node.label || shortIri(node.id);
      const cleaned = raw.includes("://") ? shortIri(raw) : raw;
      const maxUnits = dense ? 20 : 22;
      const labelText = truncateVisualUnits(cleaned, maxUnits);
      const charW = dense ? 6.6 : 6.8;
      const pillW = Math.max(52, Math.round(visualCharUnits(labelText) * charW + 18));
      return { labelText, pillW };
    };

    const selfLoopNodeIds = new Set(
      allEdges.filter((e) => e.source === e.target).map((e) => e.source),
    );

    const separateCollisions = (items: PositionedNode[]): PositionedNode[] => {
      type Rect = { x1: number; y1: number; x2: number; y2: number };
      const circleBox = (n: PositionedNode): Rect => ({
        x1: n.x - 18,
        y1: selfLoopNodeIds.has(n.id) ? n.y - 50 : n.y - 18,
        x2: n.x + 18,
        y2: n.y + 18,
      });
      const pillBox = (n: PositionedNode): Rect => ({
        x1: n.x - n.pillW / 2 - 3,
        y1: n.y + 19,
        x2: n.x + n.pillW / 2 + 3,
        y2: n.y + 38,
      });
      const overlap = (r1: Rect, r2: Rect) => {
        const ox = Math.min(r1.x2, r2.x2) - Math.max(r1.x1, r2.x1);
        const oy = Math.min(r1.y2, r2.y2) - Math.max(r1.y1, r2.y1);
        return ox > 0 && oy > 0 ? { ox, oy } : null;
      };
      const clampNode = (n: PositionedNode) => {
        const half = n.pillW / 2 + 8;
        const minY = selfLoopNodeIds.has(n.id) ? 52 : 20;
        n.x = Math.max(half, Math.min(760 - half, n.x));
        n.y = Math.max(minY, Math.min(376, n.y));
      };

      const next = items.map((n) => ({ ...n }));
      for (let pass = 0; pass < 24; pass += 1) {
        let hadCollision = false;
        for (let i = 0; i < next.length; i += 1) {
          for (let j = i + 1; j < next.length; j += 1) {
            const a = next[i];
            const b = next[j];
            const dy = Math.abs(a.y - b.y);
            if (dy >= 56) continue;

            const boxOf = (n: PositionedNode, kind: "circle" | "pill") =>
              kind === "circle" ? circleBox(n) : pillBox(n);

            const pairs: Array<["circle" | "pill", "circle" | "pill", boolean]> = [
              ["circle", "circle", false],
              ["pill", "pill", false],
              ["circle", "pill", true],
              ["pill", "circle", true],
            ];

            for (const [k1, k2, isCross] of pairs) {
              const hit = overlap(boxOf(a, k1), boxOf(b, k2));
              if (!hit) continue;
              hadCollision = true;
              const dx = b.x - a.x;
              const hDir = dx >= 0 ? 1 : -1;
              const vDir = a.y === b.y ? (j % 2 === 0 ? 1 : -1) : b.y > a.y ? 1 : -1;

              const preferVertical =
                isCross || hit.oy <= hit.ox * 0.85 || (dy < 16 && a.pillW + b.pillW > 210);
              if (preferVertical) {
                const needY = hit.oy + 3;
                const prevAy = a.y;
                const prevBy = b.y;
                a.y -= vDir * (needY / 2);
                b.y += vDir * (needY / 2);
                clampNode(a);
                clampNode(b);
                const movedY = Math.abs(a.y - prevAy) + Math.abs(b.y - prevBy);
                if (movedY < needY - 0.5) {
                  const rem = needY - movedY;
                  if (Math.abs(a.y - prevAy) < needY / 2 - 0.5) b.y += vDir * rem;
                  else a.y -= vDir * rem;
                  clampNode(a);
                  clampNode(b);
                }
                const still = overlap(boxOf(a, k1), boxOf(b, k2));
                if (still) {
                  const needX = still.ox / 2 + 2;
                  a.x -= hDir * needX;
                  b.x += hDir * needX;
                  clampNode(a);
                  clampNode(b);
                }
              } else {
                const needX = hit.ox + 4;
                const prevAx = a.x;
                const prevBx = b.x;
                a.x -= hDir * (needX / 2);
                b.x += hDir * (needX / 2);
                clampNode(a);
                clampNode(b);
                const movedX = Math.abs(a.x - prevAx) + Math.abs(b.x - prevBx);
                if (movedX < needX - 0.5) {
                  const rem = needX - movedX;
                  if (Math.abs(a.x - prevAx) < needX / 2 - 0.5) b.x += hDir * rem;
                  else a.x -= hDir * rem;
                  clampNode(a);
                  clampNode(b);
                }
              }
            }
          }
        }
        for (const n of next) clampNode(n);
        if (!hadCollision) break;
      }
      return next;
    };

    // Focused 1-hop ego-network radial layout
    if (activeTopologySource.isFocused && activeTopologySource.focusIri) {
      const centerNode =
        allNodes.find((n) => n.id === activeTopologySource.focusIri) ?? allNodes[0];
      const neighbors = allNodes.filter((n) => n.id !== centerNode.id).slice(0, 15);
      const dense = neighbors.length >= 10;
      const centerMeta = computeLabelAndWidth(centerNode, false);
      const placed: PositionedNode[] = [
        {
          ...centerNode,
          dense: false,
          x: 380,
          y: 204,
          ...centerMeta,
        },
      ];
      neighbors.forEach((node, idx) => {
        const angle = (2 * Math.PI * idx) / Math.max(1, neighbors.length) - Math.PI / 2;
        const ring = neighbors.length > 8 ? (idx % 2 === 0 ? 1 : 0.76) : 1;
        const meta = computeLabelAndWidth(node, dense);
        placed.push({
          ...node,
          dense,
          x: 380 + 286 * ring * Math.cos(angle),
          y: 204 + 152 * ring * Math.sin(angle),
          ...meta,
        });
      });
      return separateCollisions(placed);
    }

    const nonAnnotation = allNodes.filter(
      (n) =>
        n.kind !== "ANNOTATION_PROPERTY" &&
        n.kind !== "AnnotationProperty" &&
        n.kind !== "REFERENCE",
    );
    const basePool = showAnnotationProps || nonAnnotation.length === 0 ? allNodes : nonAnnotation;

    const clsPool = basePool.filter((n) => n.kind === "CLASS" || n.kind === "Class");
    const propPool = basePool.filter(
      (n) => n.kind.includes("PROPERTY") || n.kind.includes("Property"),
    );
    const indPool = basePool.filter(
      (n) => n.kind.includes("INDIVIDUAL") || n.kind.includes("Individual"),
    );

    let visible: GraphNode[];
    if (clsPool.length > 0 && propPool.length > 0) {
      const maxCls =
        indPool.length > 0 ? Math.min(8, clsPool.length) : Math.min(10, clsPool.length);
      const chosenClasses = clsPool.slice(0, maxCls);
      const chosenClassIds = new Set(chosenClasses.map((n) => n.id));
      const directNodeProps = propPool.filter((p) =>
        allEdges.some(
          (e) =>
            (e.source === p.id && chosenClassIds.has(e.target)) ||
            (e.target === p.id && chosenClassIds.has(e.source)),
        ),
      );
      const maxInd = Math.min(3, indPool.length);
      const maxProp = Math.min(16 - chosenClasses.length - maxInd, directNodeProps.length);
      const chosenProps = directNodeProps.slice(0, Math.max(0, maxProp));
      const remainingSlots = 16 - chosenClasses.length - chosenProps.length;
      const chosenInds = indPool.slice(0, Math.min(remainingSlots, indPool.length));
      const picked = [...chosenClasses, ...chosenProps, ...chosenInds];
      if (picked.length < Math.min(16, clsPool.length + chosenProps.length + indPool.length)) {
        const pickedIds = new Set(picked.map((n) => n.id));
        for (const extra of [...clsPool, ...indPool]) {
          if (picked.length >= 16) break;
          if (!pickedIds.has(extra.id)) {
            picked.push(extra);
            pickedIds.add(extra.id);
          }
        }
      }
      visible = picked;
    } else {
      visible = basePool.slice(0, 16);
    }

    if (visible.length === 0) return [];
    const clsGroup = visible.filter((n) => n.kind === "CLASS" || n.kind === "Class");
    const propGroup = visible.filter(
      (n) => n.kind.includes("PROPERTY") || n.kind.includes("Property"),
    );
    const indGroup = visible.filter(
      (n) => n.kind.includes("INDIVIDUAL") || n.kind.includes("Individual"),
    );
    const nonEmptyTiers = [clsGroup, propGroup, indGroup].filter((g) => g.length > 0);

    if (nonEmptyTiers.length <= 1) {
      const cx = 380;
      const cy = 204;
      const dense = visible.length >= 10;
      const ringNodes: PositionedNode[] = visible.map((node, idx) => {
        const angle = (2 * Math.PI * idx) / visible.length - Math.PI / 2;
        const stagger = visible.length > 8 ? (idx % 2 === 0 ? 1 : 0.76) : 1;
        const meta = computeLabelAndWidth(node, dense);
        return {
          ...node,
          dense,
          x: cx + 286 * stagger * Math.cos(angle),
          y: cy + 150 * stagger * Math.sin(angle),
          ...meta,
        };
      });
      return separateCollisions(ringNodes);
    }

    const placeBand = (items: GraphNode[], baseY: number, staggerY: number): PositionedNode[] => {
      const count = items.length;
      const dense = count >= 6;
      const xStart = dense ? 68 : 96;
      const xSpan = dense ? 624 : 568;
      return items.map((node, idx) => {
        const x = count === 1 ? 380 : xStart + (xSpan * idx) / (count - 1);
        const yOffset = dense
          ? idx % 3 === 1
            ? staggerY
            : idx % 3 === 2
              ? -Math.round(staggerY * 0.75)
              : 0
          : count > 3 && idx % 2 === 1
            ? staggerY
            : 0;
        const meta = computeLabelAndWidth(node, dense);
        return { ...node, dense, x, y: baseY + yOffset, ...meta };
      });
    };

    if (nonEmptyTiers.length === 2) {
      return separateCollisions([
        ...placeBand(nonEmptyTiers[0], 106, -28),
        ...placeBand(nonEmptyTiers[1], 304, 28),
      ]);
    }

    return separateCollisions([
      ...placeBand(clsGroup, 84, -24),
      ...placeBand(propGroup, 210, 24),
      ...placeBand(indGroup, 334, 22),
    ]);
  }, [activeTopologySource, showAnnotationProps]);

  const nodePos = useMemo(() => new Map(svgNodes.map((n) => [n.id, n])), [svgNodes]);

  const positionedEdges = useMemo(() => {
    type Box = { x1: number; y1: number; x2: number; y2: number };
    const overlapArea = (a: Box, b: Box): number => {
      const ox = Math.max(0, Math.min(a.x2, b.x2) - Math.max(a.x1, b.x1));
      const oy = Math.max(0, Math.min(a.y2, b.y2) - Math.max(a.y1, b.y1));
      return ox * oy;
    };

    const occupied: Box[] = [];
    for (const node of svgNodes) {
      occupied.push({ x1: node.x - 18, y1: node.y - 18, x2: node.x + 18, y2: node.y + 18 });
      occupied.push({
        x1: node.x - node.pillW / 2 - 3,
        y1: node.y + 19,
        x2: node.x + node.pillW / 2 + 3,
        y2: node.y + 38,
      });
    }

    const pairTotals = new Map<string, number>();
    for (const edge of activeTopologySource.edges) {
      const s = nodePos.get(edge.source);
      const t = nodePos.get(edge.target);
      if (!s || !t || s.id === t.id) continue;
      const pairKey = [s.id, t.id].sort().join("|");
      pairTotals.set(pairKey, (pairTotals.get(pairKey) ?? 0) + 1);
    }

    const pairCounts = new Map<string, number>();
    const selfLoopCountByNode = new Map<string, number>();
    const uCandidates = [0.5, 0.36, 0.64, 0.27, 0.73, 0.43, 0.57, 0.21, 0.79];
    const normalOffsets = [0, 14, -14, 24, -24, 34, -34];
    const outerRadius = 16.5;

    return activeTopologySource.edges.flatMap((edge, idx) => {
      const s = nodePos.get(edge.source);
      const t = nodePos.get(edge.target);
      if (!s || !t) return [];

      const edgeText = truncateVisualUnits(shortIri(edge.label || edge.predicate), 18);
      const pillW = Math.max(52, Math.round(visualCharUnits(edgeText) * 6.6 + 18));
      const pillH = 15;
      const strokeStyle = edgeStrokeStyle(edge.predicate, edge.label);

      if (s.id === t.id) {
        const loopIdx = selfLoopCountByNode.get(s.id) ?? 0;
        selfLoopCountByNode.set(s.id, loopIdx + 1);
        const radiusOffset = loopIdx * 18;
        const angleStep =
          loopIdx === 0 ? 0 : (loopIdx % 2 === 1 ? 1 : -1) * Math.ceil(loopIdx / 2) * 0.52;
        const centerAngle = -Math.PI / 2 + angleStep;
        const startAngle = centerAngle - 0.36;
        const endAngle = centerAngle + 0.36;
        const p0x = s.x + Math.cos(startAngle) * outerRadius;
        const p0y = s.y + Math.sin(startAngle) * outerRadius;
        const p3x = s.x + Math.cos(endAngle) * outerRadius;
        const p3y = s.y + Math.sin(endAngle) * outerRadius;
        const reach = 48 + radiusOffset;
        const c1x = Math.max(8, Math.min(752, s.x + Math.cos(centerAngle - 0.58) * reach));
        const c1y = Math.max(8, Math.min(412, s.y + Math.sin(centerAngle - 0.58) * reach));
        const c2x = Math.max(8, Math.min(752, s.x + Math.cos(centerAngle + 0.58) * reach));
        const c2y = Math.max(8, Math.min(412, s.y + Math.sin(centerAngle + 0.58) * reach));
        const pathD = `M ${p0x.toFixed(1)} ${p0y.toFixed(1)} C ${c1x.toFixed(1)} ${c1y.toFixed(1)}, ${c2x.toFixed(1)} ${c2y.toFixed(1)}, ${p3x.toFixed(1)} ${p3y.toFixed(1)}`;

        const apexX = 0.125 * p0x + 0.375 * c1x + 0.375 * c2x + 0.125 * p3x;
        const apexY = 0.125 * p0y + 0.375 * c1y + 0.375 * c2y + 0.125 * p3y;
        const dirX = Math.cos(centerAngle);
        const dirY = Math.sin(centerAngle);
        const clampX = (x: number) => Math.max(pillW / 2 + 8, Math.min(752 - pillW / 2, x));
        const clampY = (y: number) => Math.max(12, Math.min(406, y));
        const pillBoxFor = (cx: number, cy: number): Box => ({
          x1: cx - pillW / 2 - 2,
          y1: cy - 9,
          x2: cx + pillW / 2 + 2,
          y2: cy + pillH - 6,
        });
        const totalOverlap = (box: Box): number => {
          let sum = 0;
          for (const existing of occupied) sum += overlapArea(box, existing);
          return sum;
        };

        let lx = clampX(apexX);
        let ly = clampY(apexY - 4);
        let bestOverlap = totalOverlap(pillBoxFor(lx, ly));

        if (bestOverlap > 0) {
          const xShifts = [0, 24, -24, 48, -48, 72, -72];
          outer: for (let step = 0; step <= 5; step += 1) {
            const outwardDist = step * 18;
            const stepBases: Array<[number, number]> = [
              [apexX, apexY - 4 - outwardDist],
              [apexX + dirX * outwardDist, apexY - 4 + dirY * outwardDist],
              [apexX, apexY - 4 + outwardDist],
            ];
            for (const [bx, by] of stepBases) {
              for (const dx of xShifts) {
                const cx = clampX(bx + dx);
                const cy = clampY(by);
                const ov = totalOverlap(pillBoxFor(cx, cy));
                if (ov < bestOverlap) {
                  bestOverlap = ov;
                  lx = cx;
                  ly = cy;
                  if (ov === 0) break outer;
                }
              }
            }
          }
        }

        const leader =
          Math.hypot(lx - apexX, ly - apexY) > 22
            ? { apexX, apexY }
            : null;

        occupied.push(pillBoxFor(lx, ly));
        return [{ edge, pathD, strokeStyle, lx, ly, edgeText, pillW, showPill: true, leader }];
      }

      const pairKey = [s.id, t.id].sort().join("|");
      const totalForPair = pairTotals.get(pairKey) ?? 1;
      const seen = pairCounts.get(pairKey) ?? 0;
      pairCounts.set(pairKey, seen + 1);

      const sameBand = Math.abs(s.y - t.y) <= 28;
      let pathD: string;
      let pointAt: (u: number, nOff: number) => { x: number; y: number };
      let preferredMidpoint: { x: number; y: number } | null = null;

      if (totalForPair > 1) {
        const canonSign = s.id < t.id ? 1 : -1;
        const cdx = (t.x - s.x) * canonSign;
        const cdy = (t.y - s.y) * canonSign;
        const clen = Math.hypot(cdx, cdy) || 1;
        const cnx = -cdy / clen;
        const cny = cdx / clen;
        const tier = Math.floor(seen / 2) + 1;
        const bend = (seen % 2 === 0 ? 1 : -1) * 18 * tier;
        const cx = (s.x + t.x) / 2 + cnx * bend;
        const cy = Math.max(16, Math.min(404, (s.y + t.y) / 2 + cny * bend));
        const dsx = cx - s.x;
        const dsy = cy - s.y;
        const dsLen = Math.hypot(dsx, dsy) || 1;
        const p0x = s.x + (dsx / dsLen) * outerRadius;
        const p0y = s.y + (dsy / dsLen) * outerRadius;
        const dtx = t.x - cx;
        const dty = t.y - cy;
        const dtLen = Math.hypot(dtx, dty) || 1;
        const p2x = t.x - (dtx / dtLen) * outerRadius;
        const p2y = t.y - (dty / dtLen) * outerRadius;
        pathD = `M ${p0x.toFixed(1)} ${p0y.toFixed(1)} Q ${cx.toFixed(1)} ${cy.toFixed(1)} ${p2x.toFixed(1)} ${p2y.toFixed(1)}`;
        preferredMidpoint = {
          x: 0.25 * p0x + 0.5 * cx + 0.25 * p2x,
          y: 0.25 * p0y + 0.5 * cy + 0.25 * p2y,
        };
        pointAt = (u: number, nOff: number) => {
          const omt = 1 - u;
          const bx = omt * omt * p0x + 2 * omt * u * cx + u * u * p2x;
          const by = omt * omt * p0y + 2 * omt * u * cy + u * u * p2y;
          return { x: bx + cnx * nOff, y: by + cny * nOff };
        };
      } else if (sameBand) {
        const midX = (s.x + t.x) / 2;
        const arcDir = Math.min(s.y, t.y) < 180 ? -1 : 1;
        const spanBoost = Math.min(32, Math.abs(t.x - s.x) * 0.08);
        const ctrlY = Math.max(
          18,
          Math.min(
            402,
            (arcDir < 0 ? Math.min(s.y, t.y) : Math.max(s.y, t.y)) +
              arcDir * (42 + spanBoost),
          ),
        );
        const dsx = midX - s.x;
        const dsy = ctrlY - s.y;
        const dsLen = Math.hypot(dsx, dsy) || 1;
        const p0x = s.x + (dsx / dsLen) * outerRadius;
        const p0y = s.y + (dsy / dsLen) * outerRadius;
        const dtx = t.x - midX;
        const dty = t.y - ctrlY;
        const dtLen = Math.hypot(dtx, dty) || 1;
        const p2x = t.x - (dtx / dtLen) * outerRadius;
        const p2y = t.y - (dty / dtLen) * outerRadius;
        pathD = `M ${p0x.toFixed(1)} ${p0y.toFixed(1)} Q ${midX.toFixed(1)} ${ctrlY.toFixed(1)} ${p2x.toFixed(1)} ${p2y.toFixed(1)}`;
        pointAt = (u: number, nOff: number) => {
          const omt = 1 - u;
          const bx = omt * omt * p0x + 2 * omt * u * midX + u * u * p2x;
          const by = omt * omt * p0y + 2 * omt * u * ctrlY + u * u * p2y;
          return { x: bx, y: by + nOff * 0.55 };
        };
      } else {
        const dx = t.x - s.x;
        const dy = t.y - s.y;
        const len = Math.hypot(dx, dy) || 1;
        const ux = dx / len;
        const uy = dy / len;
        const nx = -uy;
        const ny = ux;
        const trim = len > outerRadius * 2 + 4 ? outerRadius : 0;
        const p0x = s.x + ux * trim;
        const p0y = s.y + uy * trim;
        const p2x = t.x - ux * trim;
        const p2y = t.y - uy * trim;
        const segDx = p2x - p0x;
        const segDy = p2y - p0y;
        pathD = `M ${p0x.toFixed(1)} ${p0y.toFixed(1)} L ${p2x.toFixed(1)} ${p2y.toFixed(1)}`;
        pointAt = (u: number, nOff: number) => ({
          x: p0x + segDx * u + nx * nOff,
          y: p0y + segDy * u + ny * nOff,
        });
      }

      let bestX = preferredMidpoint ? preferredMidpoint.x : (s.x + t.x) / 2;
      let bestY = preferredMidpoint ? preferredMidpoint.y : (s.y + t.y) / 2;
      let bestU = 0.5;
      let bestOverlap = Number.POSITIVE_INFINITY;
      let bestCost = Number.POSITIVE_INFINITY;

      if (preferredMidpoint) {
        const cx = Math.max(pillW / 2 + 8, Math.min(752 - pillW / 2, preferredMidpoint.x));
        const cy = Math.max(14, Math.min(406, preferredMidpoint.y));
        const midBox: Box = {
          x1: cx - pillW / 2 - 2,
          y1: cy - 9,
          x2: cx + pillW / 2 + 2,
          y2: cy + pillH - 6,
        };
        let ov = 0;
        for (const box of occupied) ov += overlapArea(midBox, box);
        bestX = cx;
        bestY = cy;
        bestU = 0.5;
        bestOverlap = ov;
        bestCost = ov * 1000;
      }

      if (!preferredMidpoint || bestOverlap > 0) {
        for (const u of uCandidates) {
          const orderedOffsets = idx % 2 === 0 ? normalOffsets : [0, -14, 14, -24, 24, -34, 34];
          for (const nOff of orderedOffsets) {
            const pt = pointAt(u, nOff);
            const cx = Math.max(pillW / 2 + 8, Math.min(752 - pillW / 2, pt.x));
            const cy = Math.max(14, Math.min(406, pt.y));
            const candBox: Box = {
              x1: cx - pillW / 2 - 2,
              y1: cy - 9,
              x2: cx + pillW / 2 + 2,
              y2: cy + pillH - 6,
            };
            let ov = 0;
            for (const box of occupied) {
              ov += overlapArea(candBox, box);
            }
            const driftPenalty = Math.abs(u - 0.5) * 14 + Math.abs(nOff) * 0.25;
            const cost = ov * 1000 + driftPenalty;
            if (cost < bestCost) {
              bestCost = cost;
              bestOverlap = ov;
              bestX = cx;
              bestY = cy;
              bestU = u;
            }
            if (ov === 0 && driftPenalty < 2.5) break;
          }
          if (bestOverlap === 0 && bestCost < 2.5) break;
        }
      }

      const showPill = activeTopologySource.isFocused ? bestOverlap <= 4 : bestOverlap === 0;
      if (showPill) {
        occupied.push({
          x1: bestX - pillW / 2 - 2,
          y1: bestY - 9,
          x2: bestX + pillW / 2 + 2,
          y2: bestY + pillH - 6,
        });
      }

      const anchor = pointAt(bestU, 0);
      const leader =
        showPill && Math.hypot(bestX - anchor.x, bestY - anchor.y) >= 24
          ? { apexX: anchor.x, apexY: anchor.y }
          : null;

      return [{ edge, pathD, strokeStyle, lx: bestX, ly: bestY, edgeText, pillW, showPill, leader }];
    });
  }, [activeTopologySource, nodePos, svgNodes]);

  function exportSvgFigure() {
    if (!svgRef.current || typeof window === "undefined") return;
    const svgNs = "http://www.w3.org/2000/svg";
    const rootStyle = window.getComputedStyle(document.documentElement);
    const clone = svgRef.current.cloneNode(true) as SVGSVGElement;
    // Omit interactive dashed selection ring, hit targets, and UI-only tooltip copy in publication figures
    clone.querySelectorAll(".og-svg-selection-ring, .og-svg-hit-target").forEach((el) => el.remove());
    clone.querySelectorAll("title").forEach((el) => {
      if (el.textContent) {
        el.textContent = sanitizeExportSvgTitle(el.textContent);
      }
    });
    clone.querySelectorAll(".og-svg-label-pill").forEach((el) => {
      el.setAttribute("stroke", "var(--og-border-strong)");
    });
    clone.removeAttribute("class");
    clone.setAttribute("xmlns", svgNs);
    const exportW = 760;
    const graphH = 420;
    const legendH = 50;
    const exportH = graphH + legendH;
    clone.setAttribute("viewBox", `0 0 ${exportW} ${exportH}`);
    clone.setAttribute("width", String(exportW));
    clone.setAttribute("height", String(exportH));
    clone.setAttribute(
      "font-family",
      "Geist, -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif",
    );
    const bgRect = document.createElementNS(svgNs, "rect");
    bgRect.setAttribute("width", String(exportW));
    bgRect.setAttribute("height", String(exportH));
    bgRect.setAttribute("fill", "var(--og-canvas)");
    clone.insertBefore(bgRect, clone.firstChild);

    // Embed compact self-contained publication legend footer (B&W monograms + edge cues + provenance)
    const legendGroup = document.createElementNS(svgNs, "g");
    legendGroup.setAttribute("class", "og-svg-legend");
    const legendBg = document.createElementNS(svgNs, "rect");
    legendBg.setAttribute("x", "0");
    legendBg.setAttribute("y", String(graphH));
    legendBg.setAttribute("width", String(exportW));
    legendBg.setAttribute("height", String(legendH));
    legendBg.setAttribute("fill", "var(--og-surface)");
    legendGroup.appendChild(legendBg);
    const legendRule = document.createElementNS(svgNs, "line");
    legendRule.setAttribute("x1", "0");
    legendRule.setAttribute("y1", String(graphH));
    legendRule.setAttribute("x2", String(exportW));
    legendRule.setAttribute("y2", String(graphH));
    legendRule.setAttribute("stroke", "var(--og-border)");
    legendRule.setAttribute("stroke-width", "1");
    legendGroup.appendChild(legendRule);

    const cy = graphH + 17;
    const legendItems = [
      { x: 16, kind: "CLASS" as const, color: "var(--og-primary)", monogramFill: "var(--og-white)", monogram: "C", label: "owl:Class" },
      { x: 89, kind: "PROPERTY" as const, color: "var(--og-purple)", monogramFill: "var(--og-purple)", monogram: "P", label: "Property" },
      { x: 158, kind: "INDIVIDUAL" as const, color: "var(--og-success)", monogramFill: "var(--og-success)", monogram: "I", label: "owl:NamedIndividual" },
    ];
    for (const item of legendItems) {
      if (item.kind === "CLASS") {
        const dot = document.createElementNS(svgNs, "circle");
        dot.setAttribute("cx", String(item.x));
        dot.setAttribute("cy", String(cy));
        dot.setAttribute("r", "6.5");
        dot.setAttribute("fill", item.color);
        legendGroup.appendChild(dot);
      } else if (item.kind === "PROPERTY") {
        const sq = document.createElementNS(svgNs, "rect");
        sq.setAttribute("x", String(item.x - 6));
        sq.setAttribute("y", String(cy - 6));
        sq.setAttribute("width", "12");
        sq.setAttribute("height", "12");
        sq.setAttribute("rx", "2.5");
        sq.setAttribute("fill", "url(#og-hatch-property)");
        sq.setAttribute("stroke", item.color);
        sq.setAttribute("stroke-width", "1.4");
        legendGroup.appendChild(sq);
        const halo = document.createElementNS(svgNs, "circle");
        halo.setAttribute("cx", String(item.x));
        halo.setAttribute("cy", String(cy));
        halo.setAttribute("r", "4.2");
        halo.setAttribute("fill", "var(--og-surface)");
        legendGroup.appendChild(halo);
      } else {
        const hex = document.createElementNS(svgNs, "polygon");
        hex.setAttribute("points", hexagonPoints(item.x, cy, 6.8));
        hex.setAttribute("fill", "var(--og-success-soft)");
        hex.setAttribute("stroke", item.color);
        hex.setAttribute("stroke-width", "1.5");
        hex.setAttribute("stroke-linejoin", "round");
        legendGroup.appendChild(hex);
      }
      const mono = document.createElementNS(svgNs, "text");
      mono.setAttribute("x", String(item.x));
      mono.setAttribute("y", String(cy + 3));
      mono.setAttribute("font-size", "8.5");
      mono.setAttribute("font-weight", "700");
      mono.setAttribute("fill", item.monogramFill);
      mono.setAttribute("text-anchor", "middle");
      mono.textContent = item.monogram;
      legendGroup.appendChild(mono);

      const txt = document.createElementNS(svgNs, "text");
      txt.setAttribute("x", String(item.x + 11));
      txt.setAttribute("y", String(cy + 3.5));
      txt.setAttribute("font-size", "10");
      txt.setAttribute("font-weight", "600");
      txt.setAttribute("fill", "var(--og-ink)");
      txt.textContent = item.label;
      legendGroup.appendChild(txt);
    }

    // Compact edge-kind legend cues for B&W / print distinguishability
    const edgeLegendItems = [
      { x1: 288, x2: 304, label: "subClassOf", width: "1.6", dash: "" },
      { x1: 374, x2: 390, label: "rdf:type", width: "1.35", dash: "4 3" },
      { x1: 446, x2: 462, label: "domain / range", width: "1.35", dash: "6 2" },
    ];
    for (const cue of edgeLegendItems) {
      const line = document.createElementNS(svgNs, "line");
      line.setAttribute("x1", String(cue.x1));
      line.setAttribute("y1", String(cy));
      line.setAttribute("x2", String(cue.x2));
      line.setAttribute("y2", String(cy));
      line.setAttribute("stroke", "var(--og-edge-stroke)");
      line.setAttribute("stroke-width", cue.width);
      if (cue.dash) line.setAttribute("stroke-dasharray", cue.dash);
      legendGroup.appendChild(line);

      const labelEl = document.createElementNS(svgNs, "text");
      labelEl.setAttribute("x", String(cue.x2 + 4));
      labelEl.setAttribute("y", String(cy + 3.5));
      labelEl.setAttribute("font-size", "10");
      labelEl.setAttribute("font-weight", "600");
      labelEl.setAttribute("fill", "var(--og-ink-secondary)");
      labelEl.textContent = cue.label;
      legendGroup.appendChild(labelEl);
    }

    // Right-aligned subsetting & revision provenance footnote on dedicated lower line (zero legend collision)
    const shownNodes = svgNodes.length;
    const totalNodes = activeTopologySource.isFocused
      ? Math.max(activeTopologySource.nodes.length, shownNodes)
      : Math.max(allEntitiesTotal, shownNodes);
    const shownEdges = positionedEdges.length;
    const totalEdges = activeTopologySource.isFocused
      ? Math.max(activeTopologySource.edges.length, shownEdges)
      : Math.max(graph?.totalEdgeCount ?? 0, shownEdges);
    const revShort = revision ? revision.replace(/^sha256:/i, "").slice(0, 8) : "draft";
    const isTruncated = shownNodes < totalNodes || shownEdges < totalEdges;
    const footnote = document.createElementNS(svgNs, "text");
    footnote.setAttribute("class", "og-svg-provenance");
    footnote.setAttribute("x", String(exportW - 12));
    footnote.setAttribute("y", String(graphH + 39));
    footnote.setAttribute("font-size", "10");
    footnote.setAttribute("font-weight", "500");
    footnote.setAttribute("fill", "var(--og-ink-muted)");
    footnote.setAttribute("text-anchor", "end");
    footnote.textContent = isTruncated
      ? `Showing ${shownNodes} of ${totalNodes} nodes · ${shownEdges} of ${totalEdges} edges · rev ${revShort}`
      : `${shownNodes} nodes · ${shownEdges} edges · rev ${revShort}`;
    legendGroup.appendChild(footnote);

    clone.appendChild(legendGroup);

    const serializer = new XMLSerializer();
    let svgMarkup = serializer.serializeToString(clone);
    svgMarkup = svgMarkup.replace(
      /var\((--og-[a-z0-9-]+)(?:\s*,\s*([^)]+))?\)/gi,
      (_m, varName: string, fallback?: string) => {
        const resolved = rootStyle.getPropertyValue(varName).trim() || fallback?.trim() || "currentColor";
        return resolved.replace(/"/g, "'");
      },
    );
    if (!svgMarkup.includes('xmlns="http://www.w3.org/2000/svg"')) {
      svgMarkup = svgMarkup.replace("<svg", '<svg xmlns="http://www.w3.org/2000/svg"');
    }
    const blob = new Blob([`<?xml version="1.0" encoding="UTF-8"?>\n${svgMarkup}\n`], {
      type: "image/svg+xml;charset=utf-8",
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = `ontology-topology-${revision ? revision.slice(7, 15) : "figure"}.svg`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  }

  return (
    <section className="collab-card">
      <header>
        <div>
          <span className="step">02</span>
          <h2>Live Ontology Topology</h2>
        </div>
        <small>
          {activeTopologySource.isFocused
            ? `1-Hop Ego Network (${svgNodes.length} nodes · ${positionedEdges.length} edges)`
            : `Showing ${svgNodes.length} of ${allEntitiesTotal} nodes · ${positionedEdges.length} of ${graph?.totalEdgeCount ?? 0} edges`}
        </small>
      </header>
      <div className="og-row-between">
        <div className="og-row-wrap">
          {inspectedEntityIri ? (
            <button
              type="button"
              className={`btn ${focusNeighborhood ? "primary" : "secondary"} sm`}
              aria-pressed={focusNeighborhood}
              onClick={onToggleFocusNeighborhood}
            >
              {focusNeighborhood ? "Showing 1-Hop Neighborhood" : "Focus 1-Hop Neighborhood"}
            </button>
          ) : null}
          {annotationPropertyCount > 0 && !activeTopologySource.isFocused ? (
            <label htmlFor="ont-show-ann-props" className="og-check-row">
              <input
                id="ont-show-ann-props"
                type="checkbox"
                checked={showAnnotationProps}
                onChange={(e) => onShowAnnotationPropsChange(e.target.checked)}
              />
              <span>Annotation properties ({annotationPropertyCount})</span>
            </label>
          ) : null}
        </div>
        {svgNodes.length > 0 ? (
          <button type="button" className="btn secondary sm og-no-print" onClick={exportSvgFigure}>
            Export SVG
          </button>
        ) : null}
      </div>

      {svgNodes.length === 0 ? (
        <p className="empty">No entities authored yet. Add a class or import an RDF/OWL file to render the topology graph.</p>
      ) : (
        <>
          <div
            className="og-svg-scroll-frame"
            tabIndex={0}
            role="region"
            aria-label="Ontology topology graph viewport"
          >
            <svg
              ref={svgRef}
              viewBox="0 0 760 420"
              role="group"
              aria-label="Live Ontology Topology Graph"
              className="og-svg-canvas"
            >
            <defs>
              <pattern id="og-dot-grid" width="20" height="20" patternUnits="userSpaceOnUse">
                <circle cx="1" cy="1" r="1" fill="var(--og-border)" />
              </pattern>
              <pattern id="og-hatch-property" width="5" height="5" patternUnits="userSpaceOnUse" patternTransform="rotate(45)">
                <rect width="5" height="5" fill="var(--og-surface)" />
                <rect width="5" height="5" fill="var(--og-purple)" fillOpacity="0.18" />
                <line x1="2.5" y1="0" x2="2.5" y2="5" stroke="var(--og-purple)" strokeWidth="1.8" />
              </pattern>
              <marker
                id="og-arrow"
                viewBox="0 0 9 9"
                refX="8.2"
                refY="4.5"
                markerWidth="9"
                markerHeight="9"
                markerUnits="userSpaceOnUse"
                orient="auto"
              >
                <path d="M 0.8 1.2 L 8.2 4.5 L 0.8 7.8 z" fill="var(--og-edge-stroke)" />
              </marker>
            </defs>
            <rect width="760" height="420" fill="url(#og-dot-grid)" />
            {positionedEdges.map(({ edge, pathD, strokeStyle }) => (
              <g key={`line-${edge.id}`}>
                <title>{`${shortIri(edge.source)} — ${edge.label || shortIri(edge.predicate)} → ${shortIri(edge.target)}`}</title>
                <path
                  d={pathD}
                  fill="none"
                  stroke="var(--og-edge-stroke)"
                  strokeWidth={strokeStyle.strokeWidth}
                  strokeDasharray={strokeStyle.strokeDasharray}
                  markerEnd="url(#og-arrow)"
                />
              </g>
            ))}
            <g className="og-svg-node-glyphs">
              {svgNodes.map((node) => {
                const isClass = node.kind === "CLASS" || node.kind === "Class";
                const isInd = node.kind.includes("INDIVIDUAL") || node.kind.includes("Individual");
                const fill = isClass ? "var(--og-primary)" : isInd ? "var(--og-success)" : "var(--og-purple)";
                const monogram = isClass ? "C" : isInd ? "I" : "P";
                const fullLabel = node.label || shortIri(node.id);
                const isSelected = inspectedEntityIri === node.id;
                return (
                  <g
                    key={`glyph-${node.id}`}
                    role="button"
                    tabIndex={0}
                    aria-label={`Inspect ${fullLabel} (${humanizeEnum(node.kind)})`}
                    onClick={() => onInspectNode(node.id, node.kind, true)}
                    onKeyDown={(event) => {
                      if (event.key === "Enter" || event.key === " ") {
                        event.preventDefault();
                        onInspectNode(node.id, node.kind, true);
                      }
                    }}
                  >
                    <title>{`${fullLabel} (${humanizeEnum(node.kind)}) — click to inspect ${node.id}`}</title>
                    <circle className="og-svg-hit-target" cx={node.x} cy={node.y} r="20" fill="transparent" />
                    {isSelected ? (
                      <circle
                        className="og-svg-selection-ring"
                        cx={node.x}
                        cy={node.y}
                        r="19"
                        fill="none"
                        stroke="var(--og-ink)"
                        strokeWidth="1.75"
                        strokeDasharray="3 2"
                      />
                    ) : null}
                    {isClass ? (
                      <>
                        <circle cx={node.x} cy={node.y} r="14" fill={fill} stroke="var(--og-surface)" strokeWidth="2.5" />
                        <circle cx={node.x} cy={node.y} r="10.5" fill="none" stroke="var(--og-surface)" strokeOpacity="0.65" strokeWidth="1" />
                      </>
                    ) : isInd ? (
                      <polygon
                        points={hexagonPoints(node.x, node.y, 15)}
                        fill="var(--og-success-soft)"
                        stroke="var(--og-success)"
                        strokeWidth="2.4"
                        strokeLinejoin="round"
                      />
                    ) : (
                      <>
                        <rect
                          x={node.x - 12}
                          y={node.y - 12}
                          width="24"
                          height="24"
                          rx="5"
                          fill="url(#og-hatch-property)"
                          stroke="var(--og-purple)"
                          strokeWidth="2.3"
                        />
                        <circle cx={node.x} cy={node.y} r="5.8" fill="var(--og-surface)" />
                      </>
                    )}
                    <text
                      x={node.x}
                      y={node.y + 3.5}
                      fontSize="10"
                      fontWeight="700"
                      fill={isClass ? "var(--og-white)" : isInd ? "var(--og-success)" : "var(--og-purple)"}
                      textAnchor="middle"
                      aria-hidden="true"
                    >
                      {monogram}
                    </text>
                  </g>
                );
              })}
            </g>
            <g className="og-svg-node-labels">
              {svgNodes.map((node) => {
                const fullLabel = node.label || shortIri(node.id);
                const isSelected = inspectedEntityIri === node.id;
                return (
                  <g
                    key={`label-${node.id}`}
                    aria-hidden="true"
                    onClick={() => onInspectNode(node.id, node.kind, true)}
                  >
                    <title>{`${fullLabel} (${humanizeEnum(node.kind)}) — click to inspect ${node.id}`}</title>
                    <rect
                      className="og-svg-label-pill"
                      x={node.x - node.pillW / 2}
                      y={node.y + 20}
                      width={node.pillW}
                      height="16"
                      rx="6"
                      fill="var(--og-surface)"
                      fillOpacity="0.96"
                      stroke={isSelected ? "var(--og-ink)" : "var(--og-border-strong)"}
                      strokeWidth="1"
                    />
                    <text
                      x={node.x}
                      y={node.y + 31.5}
                      fontSize="var(--og-text-xs)"
                      fontWeight="600"
                      fill="var(--og-ink)"
                      textAnchor="middle"
                      direction={hasStrongRtlLead(node.labelText) ? "rtl" : "ltr"}
                      unicodeBidi="isolate"
                    >
                      {node.labelText}
                    </text>
                  </g>
                );
              })}
            </g>
            {positionedEdges.map(({ edge, lx, ly, edgeText, pillW, showPill, leader }) =>
              showPill ? (
                <g key={`pill-${edge.id}`}>
                  <title>{`${shortIri(edge.source)} — ${edge.label || shortIri(edge.predicate)} → ${shortIri(edge.target)}`}</title>
                  {leader ? (
                    <line
                      className="og-svg-leader"
                      x1={leader.apexX}
                      y1={leader.apexY}
                      x2={lx}
                      y2={ly}
                      stroke="var(--og-border-strong)"
                      strokeWidth="0.9"
                      strokeDasharray="2 2"
                    />
                  ) : null}
                  <rect
                    x={lx - pillW / 2}
                    y={ly - 8}
                    width={pillW}
                    height="15"
                    rx="6"
                    fill="var(--og-surface)"
                    fillOpacity="0.96"
                    stroke="var(--og-border-strong)"
                    strokeWidth="0.9"
                  />
                  <text
                    x={lx}
                    y={ly + 3}
                    fontSize="var(--og-text-xs)"
                    fontWeight="600"
                    fill="var(--og-ink-secondary)"
                    textAnchor="middle"
                    direction={hasStrongRtlLead(edgeText) ? "rtl" : "ltr"}
                    unicodeBidi="isolate"
                  >
                    {edgeText}
                  </text>
                </g>
              ) : null,
            )}
            </svg>
          </div>
          <div className="og-legend">
            <span>
              <svg aria-hidden="true" width="14" height="14" viewBox="0 0 14 14">
                <circle cx="7" cy="7" r="6.5" fill="var(--og-primary)" />
                <text x="7" y="10" fontSize="8.5" fontWeight="700" fill="var(--og-white)" textAnchor="middle">C</text>
              </svg>
              owl:Class
            </span>
            <span>
              <svg aria-hidden="true" width="14" height="14" viewBox="0 0 14 14">
                <rect x="1" y="1" width="12" height="12" rx="2.5" fill="var(--og-surface)" stroke="var(--og-purple)" strokeWidth="1.4" />
                <rect x="1.7" y="1.7" width="10.6" height="10.6" rx="1.8" fill="var(--og-purple)" fillOpacity="0.18" />
                <path d="M 2 10 L 10 2 M 5 12 L 12 5" stroke="var(--og-purple)" strokeWidth="1.5" />
                <circle cx="7" cy="7" r="4" fill="var(--og-surface)" />
                <text x="7" y="10" fontSize="8.5" fontWeight="700" fill="var(--og-purple)" textAnchor="middle">P</text>
              </svg>
              Property
            </span>
            <span>
              <svg aria-hidden="true" width="14" height="14" viewBox="0 0 14 14">
                <polygon points={hexagonPoints(7, 7, 6.2)} fill="var(--og-success-soft)" stroke="var(--og-success)" strokeWidth="1.5" strokeLinejoin="round" />
                <text x="7" y="10" fontSize="8.5" fontWeight="700" fill="var(--og-success)" textAnchor="middle">I</text>
              </svg>
              owl:NamedIndividual
            </span>
            <span>
              <svg aria-hidden="true" width="18" height="10" viewBox="0 0 18 10">
                <line x1="1" y1="5" x2="17" y2="5" stroke="var(--og-edge-stroke)" strokeWidth="1.6" />
              </svg>
              subClassOf
            </span>
            <span>
              <svg aria-hidden="true" width="18" height="10" viewBox="0 0 18 10">
                <line x1="1" y1="5" x2="17" y2="5" stroke="var(--og-edge-stroke)" strokeWidth="1.35" strokeDasharray="4 3" />
              </svg>
              rdf:type
            </span>
            <span>
              <svg aria-hidden="true" width="18" height="10" viewBox="0 0 18 10">
                <line x1="1" y1="5" x2="17" y2="5" stroke="var(--og-edge-stroke)" strokeWidth="1.35" strokeDasharray="6 2" />
              </svg>
              domain / range
            </span>
          </div>
        </>
      )}

      {children}
    </section>
  );
}
