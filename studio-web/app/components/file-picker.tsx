// SPDX-License-Identifier: Apache-2.0
"use client";

import { ChangeEvent, useId } from "react";

type FilePickerProps = {
  accept: string;
  buttonLabel: string;
  emptyHint: string;
  fileName?: string;
  fileSize?: number;
  disabled?: boolean;
  required?: boolean;
  onChange: (event: ChangeEvent<HTMLInputElement>) => void;
};

function formatBytes(bytes?: number): string {
  if (!bytes || bytes <= 0) return "";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

export function FilePicker({
  accept,
  buttonLabel,
  emptyHint,
  fileName,
  fileSize,
  disabled = false,
  required = false,
  onChange,
}: FilePickerProps) {
  const inputId = useId();
  const sizeLabel = formatBytes(fileSize);

  return (
    <label htmlFor={inputId} className={`og-file-picker ${disabled ? "disabled" : ""}`}>
      <input
        id={inputId}
        type="file"
        accept={accept}
        disabled={disabled}
        required={required}
        className="og-sr-only"
        onChange={onChange}
      />
      <div className="og-file-picker-meta">
        <span className="og-file-picker-name">{fileName || "No file chosen"}</span>
        <span className="og-file-picker-hint">
          {fileName && sizeLabel ? `${sizeLabel} ready for upload` : emptyHint}
        </span>
      </div>
      <span className="btn secondary sm">{buttonLabel}</span>
    </label>
  );
}
