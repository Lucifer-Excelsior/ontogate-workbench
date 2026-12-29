#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
import { execFileSync } from "node:child_process";
import { mkdirSync, readFileSync } from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const repoRoot = path.resolve(__dirname, "..");
const outPath = process.env.ONTOGATE_W3C_SHACL_OUT
  ? path.resolve(process.env.ONTOGATE_W3C_SHACL_OUT)
  : path.join(repoRoot, "results", "w3c-shacl-core-latest.json");

const mavenImage =
  "maven:3.9.11-eclipse-temurin-21@sha256:6fdc855a6ed81d288ca7ca37ac6ff5e9308b612485c0801d70b25a858c83d237";

mkdirSync(path.join(repoRoot, ".ci-cache", "m2"), { recursive: true });
mkdirSync(path.dirname(outPath), { recursive: true });

const relOut = path.relative(repoRoot, outPath).replace(/\\/g, "/");
const containerOut = relOut.startsWith("..") ? "/tmp/w3c-shacl-core-latest.json" : `/workspace/${relOut}`;

const uid = typeof process.getuid === "function" ? process.getuid() : 1000;
const gid = typeof process.getgid === "function" ? process.getgid() : 1000;

execFileSync(
  "docker",
  [
    "run",
    "--rm",
    "--user",
    `${uid}:${gid}`,
    "-e",
    "HOME=/tmp",
    "-v",
    `${path.join(repoRoot, ".ci-cache", "m2")}:/tmp/.m2`,
    "-v",
    `${repoRoot}:/workspace`,
    "-w",
    "/workspace/services/ontogate-api",
    mavenImage,
    "sh",
    "-lc",
    `mvn --batch-mode --no-transfer-progress -Dmaven.repo.local=/tmp/.m2 compile dependency:build-classpath -Dmdep.outputFile=/tmp/cp.txt >/dev/null && java -cp "target/classes:$(cat /tmp/cp.txt)" io.ontogate.ontology.benchmark.W3cShaclCoreEvaluatorCli /workspace/examples/benchmarks/w3c-shacl-core ${containerOut} >/dev/null`,
  ],
  { stdio: "inherit" },
);

const report = JSON.parse(readFileSync(outPath, "utf8"));
console.log(
  `W3C SHACL Core (${report.totalApprovedTests} approved tests, commit ${report.upstreamCommit.slice(0, 8)}):`,
);
console.log(
  `  Pure SHACL Core : conforms=${report.pureConformsPass}/${report.totalApprovedTests}, conforms+count=${report.pureConformsAndCountPass}/${report.totalApprovedTests}, exact-isomorphic=${report.pureExactIsomorphicPass}/${report.totalApprovedTests} (${report.pureShaclCoreDurationMs} ms)`,
);
console.log(
  `  Full Layer-4    : conforms=${report.fullLayer4ConformsPass}/${report.totalApprovedTests}, conforms+count=${report.fullLayer4ConformsAndCountPass}/${report.totalApprovedTests}, exact-isomorphic=${report.fullLayer4ExactIsomorphicPass}/${report.totalApprovedTests} (${report.fullLayer4DurationMs} ms)`,
);
console.log(`  Report written  : ${outPath}`);
