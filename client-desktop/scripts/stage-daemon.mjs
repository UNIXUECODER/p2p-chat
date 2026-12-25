import { spawn } from 'node:child_process';
import * as fsSync from 'node:fs';
import * as fs from 'node:fs/promises';
import * as os from 'node:os';
import * as path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const clientDesktopDir = path.resolve(__dirname, '..');
const repoRootDir = path.resolve(clientDesktopDir, '..');
const buildResourcesDir = path.join(clientDesktopDir, 'build-resources');
const stagedDaemonLibDir = path.join(buildResourcesDir, 'daemon', 'lib');
const stagedJreDir = path.join(buildResourcesDir, 'jre');

function readJdkMajorVersion(jdkHome) {
  try {
    const releaseText = fsSync.readFileSync(path.join(jdkHome, 'release'), 'utf8');
    const match = releaseText.match(/JAVA_VERSION="(\d+)/);
    if (!match) {
      return null;
    }
    const major = Number.parseInt(match[1], 10);
    return Number.isInteger(major) ? major : null;
  } catch {
    return null;
  }
}

function discoverJdk21Home() {
  const jlinkExe = process.platform === 'win32' ? 'jlink.exe' : 'jlink';
  const javaExe = process.platform === 'win32' ? 'java.exe' : 'java';
  const hasTools = (dir) =>
    fsSync.existsSync(path.join(dir, 'bin', jlinkExe)) &&
    fsSync.existsSync(path.join(dir, 'bin', javaExe));

  const override = process.env.P2PCHAT_JAVA_HOME?.trim();
  if (override && hasTools(override)) {
    const major = readJdkMajorVersion(override);
    if (major === null || major >= 21) {
      return override;
    }
  }

  const envHome = process.env.JAVA_HOME?.trim();
  if (envHome && hasTools(envHome)) {
    const major = readJdkMajorVersion(envHome);
    if (major !== null && major >= 21) {
      return envHome;
    }
  }

  const roots =
    process.platform === 'win32'
      ? [
          process.env.LOCALAPPDATA
            ? path.join(process.env.LOCALAPPDATA, 'Programs', 'Eclipse Adoptium')
            : '',
          process.env.ProgramFiles
            ? path.join(process.env.ProgramFiles, 'Eclipse Adoptium')
            : 'C:\\Program Files\\Eclipse Adoptium',
          path.join(os.homedir(), '.jdks'),
          process.env.ProgramFiles
            ? path.join(process.env.ProgramFiles, 'Java')
            : 'C:\\Program Files\\Java',
          process.env.ProgramFiles ? path.join(process.env.ProgramFiles, 'Microsoft') : '',
          process.env.ProgramFiles ? path.join(process.env.ProgramFiles, 'BellSoft') : '',
          process.env.ProgramFiles ? path.join(process.env.ProgramFiles, 'Zulu') : ''
        ]
      : [
          '/Library/Java/JavaVirtualMachines',
          '/usr/lib/jvm',
          path.join(os.homedir(), '.jdks'),
          path.join(os.homedir(), '.sdkman', 'candidates', 'java')
        ];

  const candidates = [];
  for (const root of roots.filter(Boolean)) {
    let entries;
    try {
      entries = fsSync.readdirSync(root, { withFileTypes: true });
    } catch {
      continue;
    }
    for (const entry of entries) {
      if (!entry.isDirectory()) {
        continue;
      }
      const direct = path.join(root, entry.name);
      const macHome = path.join(direct, 'Contents', 'Home');
      const home = hasTools(direct)
        ? direct
        : process.platform === 'darwin' && hasTools(macHome)
          ? macHome
          : null;
      if (!home) {
        continue;
      }
      const major = readJdkMajorVersion(home);
      if (major !== null && major >= 21) {
        candidates.push({ home, major, name: entry.name });
      }
    }
  }

  candidates.sort((a, b) => {
    const aExact = a.major === 21 ? 0 : 1;
    const bExact = b.major === 21 ? 0 : 1;
    if (aExact !== bExact) {
      return aExact - bExact;
    }
    return b.name.localeCompare(a.name);
  });

  return candidates.length > 0 ? candidates[0].home : null;
}

function runProcess(cmd, args, cwd, extraEnv = {}) {
  return new Promise((resolve, reject) => {
    const child = spawn(cmd, args, {
      cwd,
      stdio: 'inherit',
      shell: process.platform === 'win32' && cmd.endsWith('.bat'),
      windowsHide: true,
      env: { ...process.env, ...extraEnv }
    });
    child.once('error', reject);
    child.once('exit', (code) => {
      if (code === 0) {
        resolve();
      } else {
        reject(new Error(`${cmd} ${args.join(' ')} exited with code ${code}`));
      }
    });
  });
}

async function main() {
  const jdk21Home = discoverJdk21Home();
  if (!jdk21Home) {
    throw new Error(
      'Could not locate JDK 21+ with jlink. Set P2PCHAT_JAVA_HOME or install Temurin JDK 21.'
    );
  }
  console.log(`[stage] using JDK: ${jdk21Home}`);

  const gradlew = process.platform === 'win32' ? 'gradlew.bat' : './gradlew';
  console.log('[stage] building :node-daemon:installDist...');
  await runProcess(gradlew, [':node-daemon:installDist', '--no-daemon'], repoRootDir, {
    JAVA_HOME: jdk21Home
  });

  const builtLibDir = path.join(repoRootDir, 'node-daemon', 'build', 'install', 'node-daemon', 'lib');
  console.log(`[stage] copying daemon jars to ${stagedDaemonLibDir}...`);
  await fs.rm(path.join(buildResourcesDir, 'daemon'), { recursive: true, force: true });
  await fs.mkdir(stagedDaemonLibDir, { recursive: true });
  await fs.cp(builtLibDir, stagedDaemonLibDir, { recursive: true });

  const jlinkBin = path.join(jdk21Home, 'bin', process.platform === 'win32' ? 'jlink.exe' : 'jlink');
  const modules = [
    'java.base',
    'java.logging',
    'java.xml',
    'java.sql',
    'java.naming',
    'java.management',
    'java.instrument',
    'java.security.jgss',
    'java.security.sasl',
    'java.net.http',
    'jdk.unsupported',
    'jdk.crypto.ec',
    'jdk.crypto.cryptoki'
  ].join(',');

  console.log(`[stage] generating trimmed runtime JRE via jlink -> ${stagedJreDir}...`);
  await fs.rm(stagedJreDir, { recursive: true, force: true });
  const baseArgs = [
    '--add-modules',
    modules,
    '--strip-debug',
    '--no-man-pages',
    '--no-header-files',
    '--output',
    stagedJreDir
  ];
  try {
    await runProcess(jlinkBin, ['--compress=zip-6', ...baseArgs], clientDesktopDir);
  } catch {
    console.log('[stage] retrying jlink with --compress=2...');
    await fs.rm(stagedJreDir, { recursive: true, force: true });
    await runProcess(jlinkBin, ['--compress=2', ...baseArgs], clientDesktopDir);
  }

  const bundledJava = path.join(
    stagedJreDir,
    'bin',
    process.platform === 'win32' ? 'java.exe' : 'java'
  );
  console.log('[stage] smoke-testing bundled JRE with DaemonMain --help...');
  await runProcess(
    bundledJava,
    ['-cp', path.join(stagedDaemonLibDir, '*'), 'com.p2pchat.daemon.DaemonMain', '--help'],
    clientDesktopDir
  );
  console.log('[stage] done!');
}

main().catch((err) => {
  console.error('[stage] failed:', err);
  process.exit(1);
});
