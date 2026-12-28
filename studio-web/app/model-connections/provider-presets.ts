// SPDX-License-Identifier: Apache-2.0
// Model IDs are deliberately user-supplied: availability depends on the provider account.
export const PROVIDERS = [
  { value: "OPENAI", label: "OpenAI", endpoint: "https://api.openai.com/v1", alias: "OPENAI_API_KEY", model: "", protocol: "Chat Completions · Bearer auth; uses max_completion_tokens without temperature. Supply a supported model ID." },
  { value: "ANTHROPIC", label: "Anthropic (Claude)", endpoint: "https://api.anthropic.com/v1", alias: "ANTHROPIC_API_KEY", model: "", protocol: "Native Messages API · x-api-key auth; supply a supported Claude model ID." },
  { value: "DASHSCOPE_COMPATIBLE", label: "DashScope Compatible", endpoint: "https://dashscope.aliyuncs.com/compatible-mode/v1", alias: "DASHSCOPE_API_KEY", model: "qwen-max", protocol: "OpenAI-compatible Chat Completions protocol." },
  { value: "OPENAI_COMPATIBLE", label: "OpenAI-Compatible Gateway", endpoint: "", alias: "MODEL_API_KEY", model: "", protocol: "Third-party OpenAI-compatible gateway supporting max_tokens and temperature." },
  { value: "OLLAMA_COMPATIBLE", label: "Ollama (Local)", endpoint: "http://127.0.0.1:11434/v1", alias: "", model: "", protocol: "Local Ollama inference accessed by backend (requires private-network opt-in)." },
  { value: "LOCAL_DETERMINISTIC", label: "Local Deterministic (No API Key)", endpoint: "", alias: "", model: "local-deterministic", protocol: "Zero-key deterministic rule engine for reproducible offline demos and CI." },
] as const;

export function providerPreset(value: string) { return PROVIDERS.find(provider => provider.value === value); }
export function connectionTestSucceeded(status: string) { return status === "SUCCEEDED"; }
