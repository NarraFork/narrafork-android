#!/usr/bin/env bun
/**
 * 获取并校验自定义 Termux bootstrap（aarch64，PREFIX=/data/data/com.narrafork.box，含 proot-distro），
 * 放到 termux-app/app/src/main/cpp/bootstrap-aarch64.zip。
 *
 * 用法：
 *   bun scripts/fetch-bootstrap.ts                           # 读 package.json 的 termuxBootstrap
 *   bun scripts/fetch-bootstrap.ts --url=<url> --sha256=<h>  # 覆盖下载地址与校验和
 *   bun scripts/fetch-bootstrap.ts --verify-only             # 只校验已存在的本地 zip
 */
import { createHash } from "node:crypto";
import { createReadStream, existsSync, mkdirSync, mkdtempSync, renameSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join, resolve } from "node:path";

const ROOT = resolve(import.meta.dir, "..");
const DEST = join(ROOT, "termux-app", "app", "src", "main", "cpp", "bootstrap-aarch64.zip");
const EXPECTED_PREFIX = "/data/data/com.narrafork.box/files/usr";
const FORBIDDEN_PREFIX = "/data/data/com.termux/files/usr";

function arg(name: string): string | undefined {
	const p = `--${name}=`;
	return process.argv.slice(2).find((a) => a.startsWith(p))?.slice(p.length);
}
const flag = (n: string) => process.argv.includes(`--${n}`);

async function sha256File(path: string): Promise<string> {
	const hash = createHash("sha256");
	for await (const chunk of createReadStream(path)) hash.update(chunk as Buffer);
	return hash.digest("hex");
}

async function verifyBootstrapArchive(zipPath: string) {
	const tmp = mkdtempSync(join(tmpdir(), "nf-bootstrap-check-"));
	try {
		const list = Bun.spawnSync(["unzip", "-Z1", zipPath], { stdout: "pipe", stderr: "pipe" });
		if (list.exitCode !== 0) {
			throw new Error(`无法读取 zip 目录: ${new TextDecoder().decode(list.stderr)}`);
		}
		const entries = new Set(new TextDecoder().decode(list.stdout).split(/\r?\n/).filter(Boolean));
		for (const required of ["SYMLINKS.txt", "bin/bash", "bin/proot", "bin/proot-distro"]) {
			if (!entries.has(required)) {
				throw new Error(`bootstrap 缺少必需文件: ${required}`);
			}
		}

		// 解出 bin/bash 校验硬编码 PREFIX（防止误打官方 com.termux bootstrap）
		const ext = Bun.spawnSync(["unzip", "-qq", "-o", zipPath, "bin/bash", "bin/proot-distro", "-d", tmp], {
			stdout: "pipe",
			stderr: "pipe",
		});
		if (ext.exitCode !== 0) {
			throw new Error(`解包 bin/bash 失败: ${new TextDecoder().decode(ext.stderr)}`);
		}

		const bashBytes = await Bun.file(join(tmp, "bin", "bash")).bytes();
		const bashLatin1 = Buffer.from(bashBytes).toString("latin1");
		if (!bashLatin1.includes(EXPECTED_PREFIX)) {
			throw new Error(`bin/bash 未包含期望前缀 ${EXPECTED_PREFIX}（可能误用了官方 bootstrap）`);
		}
		if (bashLatin1.includes(FORBIDDEN_PREFIX)) {
			throw new Error(`bin/bash 包含禁止前缀 ${FORBIDDEN_PREFIX}（与包名 com.narrafork.box 冲突）`);
		}

		const pdText = Buffer.from(await Bun.file(join(tmp, "bin", "proot-distro")).bytes()).toString("utf8");
		if (!pdText.includes(EXPECTED_PREFIX)) {
			throw new Error(`bin/proot-distro 未指向期望前缀 ${EXPECTED_PREFIX}`);
		}
	} finally {
		rmSync(tmp, { recursive: true, force: true });
	}
}

const pkg = JSON.parse(await Bun.file(join(ROOT, "package.json")).text()) as {
	termuxBootstrap?: { version?: string; sha256?: string; downloadUrl?: string };
};

const expectedSha = (arg("sha256") ?? process.env.NARRAFORK_BOOTSTRAP_SHA256 ?? pkg.termuxBootstrap?.sha256)?.toLowerCase();
const url = arg("url") ?? process.env.NARRAFORK_BOOTSTRAP_URL ?? pkg.termuxBootstrap?.downloadUrl;

if (flag("verify-only")) {
	if (!existsSync(DEST)) {
		console.error(`❌ 本地不存在 ${DEST}`);
		process.exit(1);
	}
	const actualSha = await sha256File(DEST);
	if (expectedSha && actualSha !== expectedSha) {
		console.error(`❌ sha256 不匹配：期望 ${expectedSha}，实际 ${actualSha}`);
		process.exit(1);
	}
	await verifyBootstrapArchive(DEST);
	console.log(`✓ bootstrap 校验通过: ${DEST} (${(statSync(DEST).size / 1048576).toFixed(1)} MB, sha256=${actualSha})`);
	process.exit(0);
}

mkdirSync(dirname(DEST), { recursive: true });

if (existsSync(DEST) && expectedSha) {
	const existingSha = await sha256File(DEST);
	if (existingSha === expectedSha) {
		await verifyBootstrapArchive(DEST);
		console.log(`✓ 复用本地 bootstrap: ${DEST} (${(statSync(DEST).size / 1048576).toFixed(1)} MB, sha256 已校验)`);
		process.exit(0);
	}
	console.log(`→ 本地 bootstrap sha256 不一致（${existingSha}），重新下载…`);
}

if (!url) {
	console.error("❌ 缺少 bootstrap 下载地址：请在 package.json 配置 termuxBootstrap.downloadUrl，或传 --url= / NARRAFORK_BOOTSTRAP_URL。");
	process.exit(1);
}

console.log(`→ 下载 ${url}`);
const res = await fetch(url, { redirect: "follow" });
if (!res.ok || !res.body) {
	console.error(`❌ 下载失败: HTTP ${res.status} ${res.statusText}`);
	process.exit(1);
}

const buf = Buffer.from(await res.arrayBuffer());
const actualSha = createHash("sha256").update(buf).digest("hex");
if (expectedSha && actualSha !== expectedSha) {
	console.error(`❌ sha256 校验失败！期望 ${expectedSha}，实际 ${actualSha}`);
	process.exit(1);
}

const tmpDest = `${DEST}.tmp`;
writeFileSync(tmpDest, buf);
try {
	await verifyBootstrapArchive(tmpDest);
	renameSync(tmpDest, DEST);
} catch (err) {
	rmSync(tmpDest, { force: true });
	throw err;
}

console.log(`✓ bootstrap 就位: ${DEST} (${(buf.length / 1048576).toFixed(1)} MB, sha256=${actualSha})`);
