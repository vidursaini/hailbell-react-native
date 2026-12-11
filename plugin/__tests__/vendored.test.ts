import { execFileSync } from 'child_process';
import fs from 'fs';
import path from 'path';

// The React Native package compiles copies of the native SDKs. This fails when they drift apart,
// for example after a change to sdk/swift or sdk/android without `npm run sync-native`.
it('ships the same native code as sdk/swift and sdk/android', () => {
  const script = path.join(__dirname, '..', '..', 'scripts', 'sync-native.mjs');
  expect(() => execFileSync(process.execPath, [script, '--check'], { stdio: 'pipe' })).not.toThrow();
});

// android/build.gradle applies this generated Groovy file. A `$name` left in it (a version the
// Kotlin build file keeps in a val) is an unknown property to Gradle, and the app's build stops.
it('writes the Android SDK dependencies with their version numbers', () => {
  const file = path.join(__dirname, '..', '..', 'android', 'src', 'vendor', 'dependencies.gradle');
  const text = fs.readFileSync(file, 'utf8');
  expect(text).not.toContain('$');
  expect(text).toMatch(/implementation "androidx\.media3:media3-transformer:\d+\.\d+\.\d+"/);
  expect(text).toMatch(/implementation platform\("androidx\.compose:compose-bom:[\d.]+"\)/);
});
