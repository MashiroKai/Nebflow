import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';

const SCRIPT = fileURLToPath(new URL('../check-windowless-win.mjs', import.meta.url));

function makeFixture(scalaFiles, exemptions = []) {
  const dir = mkdtempSync(join(tmpdir(), 'winless-test-'));
  mkdirSync(join(dir, 'src', 'main', 'scala', 'nebflow', 'core'), { recursive: true });
  mkdirSync(join(dir, 'scripts'), { recursive: true });
  writeFileSync(
    join(dir, 'scripts', 'check-windowless-win.exemptions.json'),
    JSON.stringify({ entries: exemptions }, null, 2)
  );
  for (const [rel, content] of Object.entries(scalaFiles)) {
    const full = join(dir, rel);
    mkdirSync(join(full, '..'), { recursive: true });
    writeFileSync(full, content, 'utf8');
  }
  return dir;
}

function runCheck(root) {
  try {
    const stdout = execFileSync(process.execPath, [SCRIPT, '--root', root], { encoding: 'utf8' });
    return { code: 0, stdout, stderr: '' };
  } catch (err) {
    return {
      code: err.status ?? 1,
      stdout: err.stdout ?? '',
      stderr: err.stderr ?? '',
    };
  }
}

describe('check-windowless-win', () => {
  it('passes when task XML routes through WindowlessTaskAction.wrapTaskAction with InteractiveToken', () => {
    const root = makeFixture({
      'src/main/scala/nebflow/core/GoodTask.scala': `
        package nebflow.core
        import nebflow.shared.WindowlessTaskAction
        object GoodTask:
          def xml =
            val w = WindowlessTaskAction.wrapTaskAction("powershell.exe", "-NoProfile")
            """<Task xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
              |<Principals><Principal id="Author"><LogonType>InteractiveToken</LogonType></Principal></Principals>
              |<Actions><Exec><Command>\${w.command}</Command></Exec></Actions></Task>""".stripMargin
      `,
    });
    try {
      const res = runCheck(root);
      assert.equal(res.code, 0, res.stderr);
      assert.match(res.stdout, /PASS/);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  it('fails (negative control) when task XML bypasses WindowlessTaskAction', () => {
    const root = makeFixture({
      'src/main/scala/nebflow/core/BadTask.scala': `
        package nebflow.core
        object BadTask:
          def xml =
            """<Task xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
              |<Actions><Exec><Command>powershell.exe</Command></Exec></Actions></Task>""".stripMargin
      `,
    });
    try {
      const res = runCheck(root);
      assert.equal(res.code, 1);
      assert.match(res.stderr, /task-xml-bypass/);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  it('fails (negative control) when task XML switches LogonType to S4U', () => {
    const root = makeFixture({
      'src/main/scala/nebflow/core/BadLogon.scala': `
        package nebflow.core
        import nebflow.shared.WindowlessTaskAction
        object BadLogon:
          def xml =
            val w = WindowlessTaskAction.wrapTaskAction("powershell.exe", "-NoProfile")
            """<Task xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
              |<LogonType>S4U</LogonType></Task>""".stripMargin
      `,
    });
    try {
      const res = runCheck(root);
      assert.equal(res.code, 1);
      assert.match(res.stderr, /non-interactive-logon/);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  it('fails (negative control) when schtasks uses scala.sys.process..!!', () => {
    const root = makeFixture({
      'src/main/scala/nebflow/core/BadDecode.scala': `
        package nebflow.core
        import scala.sys.process.*
        object BadDecode:
          def q = Seq("schtasks", "/query", "/tn", "Foo").!!
      `,
    });
    try {
      const res = runCheck(root);
      assert.equal(res.code, 1);
      assert.match(res.stderr, /unsafe-schtasks-bangbang/);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });

  it('fails when an exemption is stale (0 hits)', () => {
    const root = makeFixture(
      {
        'src/main/scala/nebflow/core/Clean.scala': 'package nebflow.core\nobject Clean\n',
      },
      [
        {
          path: 'src/main/scala/nebflow/core/Clean.scala',
          reason: 'legacy',
          retirementCondition: 'migrated',
        },
      ]
    );
    try {
      const res = runCheck(root);
      assert.equal(res.code, 1);
      assert.match(res.stderr, /stale exemption/);
    } finally {
      rmSync(root, { recursive: true, force: true });
    }
  });
});
