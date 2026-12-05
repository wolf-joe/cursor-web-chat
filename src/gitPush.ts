// 决策·ahead-push / 决策·push-guard-refetch / 决策·no-dangerous-git-extend /
// 决策·shared-busy-lock:
// 仅 `git push`（当前分支，无 -u / --force）。干净或仍有未提交改动都可以，
// 不顺手 add/commit。与 pull、commit-push 共用写锁。
// 加锁后再 fetch；behind>0、fetch_failed、no_upstream、ahead===0 拒绝且不 push。
import { execFile } from "node:child_process";
import { promisify } from "node:util";
import { fetchRemoteSync, type GitSyncInfo } from "./gitSync.js";
import {
  acquireGitWriteLock,
  releaseGitWriteLock,
  GitWriteBusyError,
} from "./gitWriteLock.js";

export { GitWriteBusyError };

const execFileAsync = promisify(execFile);
const GIT_TIMEOUT_MS = 60_000;
const MAX_BUFFER = 2 * 1024 * 1024;
const ERR_SUMMARY_MAX = 400;

export interface GitPushResult {
  ok: boolean;
  branch: string | null;
  error: string | null;
}

interface GitRun {
  code: number;
  stdout: string;
  stderr: string;
}

async function gitRun(cwd: string, args: string[]): Promise<GitRun> {
  try {
    const { stdout, stderr } = await execFileAsync("git", args, {
      cwd,
      timeout: GIT_TIMEOUT_MS,
      maxBuffer: MAX_BUFFER,
      encoding: "utf8",
    });
    return { code: 0, stdout: stdout ?? "", stderr: stderr ?? "" };
  } catch (err: unknown) {
    if (err && typeof err === "object") {
      const e = err as {
        code?: number | string;
        stdout?: string;
        stderr?: string;
      };
      const code = typeof e.code === "number" ? e.code : 1;
      return {
        code,
        stdout: typeof e.stdout === "string" ? e.stdout : "",
        stderr: typeof e.stderr === "string" ? e.stderr : "",
      };
    }
    return { code: 1, stdout: "", stderr: String(err) };
  }
}

function summarizeError(run: GitRun): string {
  const raw = (run.stderr || run.stdout || `git 退出码 ${run.code}`).trim();
  const oneLine = raw.replace(/\s+/g, " ");
  if (oneLine.length <= ERR_SUMMARY_MAX) return oneLine;
  return oneLine.slice(0, ERR_SUMMARY_MAX) + "…";
}

async function isRepo(cwd: string): Promise<boolean> {
  const run = await gitRun(cwd, ["rev-parse", "--is-inside-work-tree"]);
  return run.code === 0 && run.stdout.trim() === "true";
}

async function currentBranch(cwd: string): Promise<string | null> {
  const run = await gitRun(cwd, ["branch", "--show-current"]);
  if (run.code !== 0) return null;
  return run.stdout.trim() || null;
}

/** 不能推时返回给用户的一句;可以推返回 null。 */
function pushBlockedReason(sync: GitSyncInfo): string | null {
  if (sync.status === "fetch_failed") {
    return sync.error
      ? `无法确认是否与远程同步，暂不能推送：${sync.error}`
      : "无法确认是否与远程同步，暂不能推送";
  }
  if (sync.status === "no_upstream") {
    return sync.error
      ? `当前分支没有上游，无法推送：${sync.error}`
      : "当前分支没有上游，无法推送";
  }
  const ahead = sync.ahead ?? 0;
  const behind = sync.behind ?? 0;
  if (behind > 0 && ahead > 0) {
    return `本地与远程已分叉（超前 ${ahead}、落后 ${behind}），请先处理后再推送`;
  }
  if (behind > 0) {
    return `本地落后远程 ${behind} 个提交，请先拉取再推送`;
  }
  if (ahead === 0) {
    return "没有可推送的提交";
  }
  return null;
}

/**
 * 把当前分支已有提交推到上游。
 * @throws GitWriteBusyError 同一 cwd 已有写操作在进行
 */
export async function pushToUpstream(cwd: string): Promise<GitPushResult> {
  acquireGitWriteLock(cwd);
  try {
    if (!(await isRepo(cwd))) {
      return { ok: false, branch: null, error: "不是 git 仓库" };
    }

    const branch = await currentBranch(cwd);
    // 决策·push-guard-refetch: 不信任打开 Overlay 时的旧 ahead/behind。
    const blocked = pushBlockedReason(await fetchRemoteSync(cwd));
    if (blocked) return { ok: false, branch, error: blocked };

    // 决策·no-dangerous-git-extend / 决策·no-auto-upstream: 纯 git push。
    const pushRun = await gitRun(cwd, ["push"]);
    if (pushRun.code !== 0) {
      return { ok: false, branch, error: summarizeError(pushRun) };
    }
    return { ok: true, branch, error: null };
  } finally {
    releaseGitWriteLock(cwd);
  }
}
