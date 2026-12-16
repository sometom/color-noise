import { createHash } from 'node:crypto';
import { readFileSync, statSync, readdirSync } from 'node:fs';
import { join } from 'node:path';

const token = process.env.GITHUB_TOKEN;
const repo = process.env.GITHUB_REPOSITORY;
const sha = process.env.GITHUB_SHA || '';
const shortSha = sha.slice(0, 7) || 'unknown';
const runNumber = process.env.GITHUB_RUN_NUMBER || '1';
const refName = process.env.GITHUB_REF_NAME || 'main';
const buildType = process.env.BUILD_TYPE || 'debug';
const apkDir = process.env.APK_DIR || `app/build/outputs/apk/${buildType}`;

if (!token || !repo) {
  console.error('Missing GITHUB_TOKEN or GITHUB_REPOSITORY');
  process.exit(1);
}

function findApk(dir) {
  const entries = readdirSync(dir, { withFileTypes: true });
  for (const entry of entries) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      const found = findApk(full);
      if (found) return found;
    } else if (entry.isFile() && entry.name.endsWith('.apk')) {
      return full;
    }
  }
  return null;
}

const apkPath = findApk(apkDir);
if (!apkPath) {
  console.error(`No APK found under ${apkDir}`);
  process.exit(1);
}

const apkBuffer = readFileSync(apkPath);
const sha256 = createHash('sha256').update(apkBuffer).digest('hex');
const sizeKb = (statSync(apkPath).size / 1024).toFixed(1);
const tagName = `v1.0.${runNumber}-${shortSha}`;
const assetName = `SpectralShade-${buildType}-b${runNumber}-${shortSha}.apk`;

const headers = {
  Authorization: `Bearer ${token}`,
  Accept: 'application/vnd.github+json',
  'X-GitHub-Api-Version': '2022-11-28',
  'User-Agent': 'SpectralShade-Release-Bot',
};

const releaseRes = await fetch(`https://api.github.com/repos/${repo}/releases`, {
  method: 'POST',
  headers: { ...headers, 'Content-Type': 'application/json' },
  body: JSON.stringify({
    tag_name: tagName,
    target_commitish: sha,
    name: `SpectralShade ${tagName} (${buildType})`,
    body: [
      `Automated APK build for push \`${shortSha}\` on branch \`${refName}\`.`,
      '',
      `- **Asset**: \`${assetName}\``,
      `- **Size**: ${sizeKb} KB`,
      `- **SHA-256**: \`${sha256}\``,
      `- **Build Type**: ${buildType}`,
    ].join('\n'),
    draft: false,
    prerelease: buildType !== 'release',
  }),
});

if (!releaseRes.ok) {
  const errText = await releaseRes.text();
  console.error(`Failed to create GitHub release (${releaseRes.status}): ${errText}`);
  process.exit(1);
}

const releaseData = await releaseRes.json();
const uploadBase = releaseData.upload_url.replace(/\{.*$/, '');
const uploadUrl = `${uploadBase}?name=${encodeURIComponent(assetName)}`;

const uploadRes = await fetch(uploadUrl, {
  method: 'POST',
  headers: {
    ...headers,
    'Content-Type': 'application/vnd.android.package-archive',
    'Content-Length': String(apkBuffer.length),
  },
  body: apkBuffer,
});

if (!uploadRes.ok) {
  const errText = await uploadRes.text();
  console.error(`Failed to upload APK asset (${uploadRes.status}): ${errText}`);
  process.exit(1);
}

const assetData = await uploadRes.json();
console.log(`Published ${assetName} to ${releaseData.html_url}`);
console.log(`Download URL: ${assetData.browser_download_url}`);
