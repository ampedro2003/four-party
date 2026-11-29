// Proves the linter works both ways: the valid fixture is clean, and every fp- rule fires on the
// invalid fixture. Run with `npm test` from tools/contract-lint/.
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, join } from 'node:path';

const here = dirname(fileURLToPath(import.meta.url));
const spectral = join(here, 'node_modules', '@stoplight', 'spectral-cli', 'dist', 'index.js');

function lint(fixture) {
  try {
    const out = execFileSync(
      process.execPath,
      [spectral, 'lint', join(here, 'fixtures', fixture), '--ruleset', join(here, '.spectral.yaml'), '-f', 'json', '--quiet'],
      { encoding: 'utf8' },
    );
    return JSON.parse(out || '[]');
  } catch (error) {
    // Spectral exits non-zero when it finds problems; the JSON report is still on stdout.
    return JSON.parse(error.stdout || '[]');
  }
}

let failed = false;
const fail = (message) => {
  console.error(`FAIL ${message}`);
  failed = true;
};

const validResults = lint('valid.yaml');
if (validResults.length > 0) {
  fail(`valid.yaml should be clean but got:\n${validResults.map((r) => `  ${r.code}: ${r.message}`).join('\n')}`);
} else {
  console.log('ok   valid.yaml is clean');
}

const ruleset = readFileSync(join(here, '.spectral.yaml'), 'utf8');
const ourRules = [...ruleset.matchAll(/^ {2}(fp-[a-z0-9-]+):/gm)].map((m) => m[1]);
const firedRules = new Set(lint('invalid.yaml').map((r) => r.code));

for (const rule of ourRules) {
  if (firedRules.has(rule)) console.log(`ok   ${rule} fires on invalid.yaml`);
  else fail(`${rule} did not fire on invalid.yaml`);
}

process.exit(failed ? 1 : 0);
