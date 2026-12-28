// SPDX-License-Identifier: Apache-2.0
"use client";

import Link from "next/link";

type ProductPageStateProps = {
  kind: "loading" | "empty" | "error";
  title: string;
  detail: string;
  actionLabel?: string;
  actionHref?: string;
  onAction?: () => void;
  compact?: boolean;
};

export function ProductPageState({
  kind,
  title,
  detail,
  actionLabel,
  actionHref,
  onAction,
  compact = false,
}: ProductPageStateProps) {
  return (
    <section
      className={`product-page-state ${kind} ${compact ? "compact" : ""}`}
      role={
        kind === "loading" ? "status" : kind === "error" ? "alert" : undefined
      }
      aria-live={kind === "loading" ? "polite" : undefined}
    >
      <span aria-hidden="true">
        {kind === "loading" ? "…" : kind === "error" ? "!" : "+"}
      </span>
      <div>
        <b>{title}</b>
        <p>{detail}</p>
      </div>
      {actionHref && actionLabel && (
        <Link prefetch={false} href={actionHref}>{actionLabel}</Link>
      )}
      {!actionHref && onAction && actionLabel && (
        <button onClick={onAction}>{actionLabel}</button>
      )}
    </section>
  );
}
