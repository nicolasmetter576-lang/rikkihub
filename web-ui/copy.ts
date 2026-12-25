import {
  copyFileSync,
  mkdirSync,
  readdirSync,
  readFileSync,
  rmSync,
  statSync,
  writeFileSync,
} from "node:fs";
import { join, dirname } from "node:path";

const SOURCE_DIR = "./build/client";
const TARGET_DIR = "../web/src/main/resources/static";
const LICENSES = join(SOURCE_DIR, "web-licenses.json");

type PackageLicense = { name: string; version: string; identifier?: string; text?: string };

function webLicenses() {
  const entries: PackageLicense[] = JSON.parse(readFileSync(LICENSES, "utf8"));
  // These stylesheets are inlined by Tailwind before Vite collects the JS modules.
  for (const name of ["tailwindcss", "tw-animate-css"]) {
    const dir = join("node_modules", name);
    const { version, license } = JSON.parse(readFileSync(join(dir, "package.json"), "utf8"));
    const text = readFileSync(join(dir, "LICENSE"), "utf8").trim();
    entries.push({ name, version, identifier: license, text });
  }

  // Some MIT packages only ship the SPDX identifier. Use their upstream notices.
  const copyright: Record<string, string> = {
    "@radix-ui": "2022 WorkOS",
    "@uiw": "2021 uiw",
    "react-remove-scroll-bar": "2025 Anton Korzunov <thekashey@gmail.com>",
    "rehype-katex": "Junyoung Choi <fluke8259@gmail.com>",
    "remark-math": "Junyoung Choi <fluke8259@gmail.com>",
  };
  const groups = new Map<string, string[]>();
  for (const { name, version, identifier, text } of entries) {
    const holder = copyright[name.split("/")[0]];
    let notice = text;
    if (!notice && identifier === "MIT" && holder) {
      notice = `Copyright (c) ${holder}\nSee the MIT License under "Adapted components and graphics".`;
    }
    if (!notice) throw new Error(`Missing license text for ${name}@${version}`);
    const packages = groups.get(notice) ?? [];
    packages.push(`- ${name} ${version}${identifier ? ` (${identifier})` : ""}`);
    groups.set(notice, packages);
  }
  return (
    [
      "# Web UI licenses",
      readFileSync("app/web-static-licenses.txt", "utf8").trim(),
      "## Web client packages",
      ...Array.from(groups, ([notice, names]) => `${names.join("\n")}\n\n${notice}`),
    ].join("\n\n") + "\n"
  );
}

// React Router's server pass leaves a second copy of the root stylesheet that no page references.
function isDuplicateServerCss(dir: string, name: string) {
  if (!name.startsWith("server-build-") || !name.endsWith(".css")) return false;
  const css = readFileSync(join(dir, name));
  return readdirSync(dir).some(
    (other) =>
      other.startsWith("root-") && other.endsWith(".css") && readFileSync(join(dir, other)).equals(css),
  );
}

function copyDirectory(src: string, dest: string) {
  // 确保目标目录存在
  mkdirSync(dest, { recursive: true });

  const entries = readdirSync(src, { withFileTypes: true });

  for (const entry of entries) {
    const srcPath = join(src, entry.name);
    const destPath = join(dest, entry.name);
    if (srcPath === LICENSES || isDuplicateServerCss(src, entry.name)) continue;

    if (entry.isDirectory()) {
      copyDirectory(srcPath, destPath);
    } else {
      // 确保父目录存在
      mkdirSync(dirname(destPath), { recursive: true });
      copyFileSync(srcPath, destPath);
    }
  }
}

try {
  console.log("📦 Starting build output copy...");
  console.log(`   Source: ${SOURCE_DIR}`);
  console.log(`   Target: ${TARGET_DIR}`);

  // 检查源目录是否存在
  try {
    statSync(SOURCE_DIR);
  } catch {
    console.error(`❌ Source directory not found: ${SOURCE_DIR}`);
    console.error("   Please run build first.");
    process.exit(1);
  }

  const licenses = webLicenses();
  // 清理目标目录（如果存在）
  try {
    rmSync(TARGET_DIR, { recursive: true, force: true });
    console.log("🧹 Cleaned target directory");
  } catch {
    // 目标目录不存在，忽略错误
  }

  // 复制文件
  copyDirectory(SOURCE_DIR, TARGET_DIR);
  writeFileSync(join(TARGET_DIR, "web-licenses.md"), licenses);

  console.log("✅ Build output copied successfully!");
} catch (error) {
  console.error("❌ Copy failed:", error);
  process.exit(1);
}
