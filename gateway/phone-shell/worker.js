// Private worker for exactly one approved call. Only numeric file handles can cross the read port.
const home = "/home/phone";
const initial = new Map();
const inflight = new Map();
const maxBytes = 6 * 1024 * 1024;
const fs = new InMemoryFs({}, {maxTotalBytes: 24 * 1024 * 1024});
let interpreter, serial = 0, running = false;
const send = self.postMessage.bind(self);
for (const key of ["fetch", "XMLHttpRequest", "WebSocket", "EventSource", "Worker", "importScripts",
                   "indexedDB", "caches", "BroadcastChannel", "WebTransport"]) {
  try { Object.defineProperty(self, key, {value: undefined, configurable: false}); } catch (_) {}
}
function read(index) {
  const id = ++serial;
  return new Promise((resolve, reject) => {
    inflight.set(id, {resolve, reject});
    send({kind: "read", id, index});
  });
}
function base64(data) {
  if (data.byteLength > maxBytes) throw new Error("size");
  let raw = "";
  for (let i = 0; i < data.length; i += 16384) raw += String.fromCharCode(...data.subarray(i, i + 16384));
  return btoa(raw);
}
function entry(path) {
  // Pinned 3.6.5 stores the lazy entry separately. Never materialize an entire tree for ls/stat/diff.
  if (!(fs.data instanceof Map)) throw new Error("adapter");
  return fs.data.get(path);
}
async function phoneSearch(args, run) {
  if (args[0] !== "--line-number" || args[1] !== "--no-heading" || args[2] !== "--with-filename") {
    return run(args);
  }
  const capped = args[3] === "--max-columns" && args[4] === "2000" && args[5] === "--max-columns-preview";
  // The virtual rg already prints one path:line:match per line. Leave patterns and globs untouched.
  const output = await run([args[0], args[2], ...args.slice(capped ? 6 : 3)]);
  if (capped && output.stdout) {
    output.stdout = output.stdout.split("\n").map(line => line.length <= 2000 ? line :
      line.slice(0, 2000).replace(/[\uD800-\uDBFF]$/, "") + " …").join("\n");
  }
  return output;
}
async function mount(files, arch) {
  await fs.mkdir(home, {recursive:true});
  await fs.mkdir("/tmp", {recursive:true});
  for (let index = 0; index < files.length; index++) {
    const file = files[index], path = home + "/" + file.path;
    if (file.dir) {
      await fs.mkdir(path, {recursive:true});
      initial.set(path, {dir:true});
    } else {
      const item = {index, time: new Date(file.time || 0), size:file.size};
      item.load = async () => {
        const bytes = await read(index);
        item.contents = bytes.slice();
        return bytes;
      };
      fs.writeFileLazy(path, item.load, {mtime:item.time});
      if (entry(path)?.lazy !== item.load) throw new Error("mount");
      initial.set(path, item);
    }
  }
  for (const method of ["stat", "lstat"]) {
    const original = fs[method].bind(fs);
    fs[method] = async path => {
      const item = initial.get(path), current = entry(path);
      if (item?.load && current?.lazy === item.load && item.size >= 0) {
        return {isFile:true, isDirectory:false, isSymbolicLink:false,
          mode:current.mode || 420, size:item.size, mtime:item.time};
      }
      return original(path);
    };
  }
  interpreter = new Bash({
    fs, cwd:home,
    env:{HOME:home, USER:"phone", LOGNAME:"phone", TMPDIR:"/tmp", LANG:"C.UTF-8"},
    executionLimits:{
      maxCommandCount:3000, maxCallDepth:40, maxLoopIterations:750000,
      maxFileSystemBytes:24 * 1024 * 1024, maxLiveBytes:48 * 1024 * 1024,
      maxSourceBytes:2 * 1024 * 1024, maxExecutionTimeMs:30000, maxOutputSize:2 * 1024 * 1024
    },
    customCommands:[
      // Every file is private to this call. The gateway's session wrapper sets a private umask.
      defineCommand("uname", async args => {
        const parts = {s:"Linux", n:"android-phone", r:"Android", v:"virtual", m:arch || "unknown", o:"Android"};
        const flags = (args.length ? args.join("").replace(/-/g, "") : "s").replace("a", "snrvmo");
        if (/[^snrvmo]/.test(flags)) return {stdout:"",stderr:"uname: unsupported option\n",exitCode:1};
        return {stdout:Array.from(flags, f => parts[f]).join(" ") + "\n",stderr:"",exitCode:0};
      }),
      // Hermes wraps an atomic write in this exact EXIT cleanup. If it fails,
      // the host discards every change and the private worker, including its temp file.
      defineCommand("trap", async args => {
        if (args.length === 2 && args[1] === "EXIT" &&
            (args[0] === "-" || /^rm -f \\?"\$tmp\\?"$/.test(args[0]))) {
          return {stdout:"",stderr:"",exitCode:0};
        }
        return {stdout:"",stderr:"trap: unsupported handler\n",exitCode:2};
      }),
      defineCommand("umask", async args => ({stdout:args.length ? "" : "0077\n", stderr:"", exitCode:0}))
    ]
  });
}
async function changes() {
  if (entry(home)?.type !== "directory") throw new Error("home");
  for (const [path, old] of initial) {
    if (entry(path)?.type !== (old.dir ? "directory" : "file")) throw new Error("remove");
  }
  const writes = [];
  let total = 0;
  for (const path of fs.getAllPaths()) {
    if (!path.startsWith(home + "/")) continue;
    const old = initial.get(path), current = entry(path);
    if (current?.type === "directory") {
      if (!old) writes.push({path:path.slice(home.length + 1), dir:true});
      continue;
    }
    if (current?.type !== "file") throw new Error("link");
    if (old?.load && current.lazy === old.load) continue;
    const data = await fs.readFileBuffer(path);
    if (old?.contents && data.length === old.contents.length && data.every((b,i) => b === old.contents[i])) continue;
    total += data.length;
    if (total > maxBytes || writes.length > 32) throw new Error("size");
    writes.push({path:path.slice(home.length + 1), dir:false, body:base64(data)});
  }
  // The host either commits the entire proposed change or terminates this worker.
  for (const write of writes) {
    const path = home + "/" + write.path;
    initial.set(path, write.dir ? {dir:true} : {contents:(await fs.readFileBuffer(path)).slice()});
  }
  return writes;
}
self.onmessage = async ({data}) => {
  if (data.kind === "file") {
    const pair = inflight.get(data.id);
    inflight.delete(data.id);
    if (pair && typeof data.body === "string") {
      try { pair.resolve(Uint8Array.from(atob(data.body), c => c.charCodeAt(0))); }
      catch (_) { pair.reject(new Error("EIO")); }
    } else if (pair) pair.reject(new Error("EACCES"));
    return;
  }
  if (running) return;
  running = true;
  try {
    if (!interpreter) await mount(data.files, data.arch);
    const result = await interpreter.exec(data.command, {cwd:data.cwd || home, stdin:data.stdin || ""});
    const output = result.stdout + result.stderr;
    send({kind:"result", output:output.slice(-1048576), truncated:output.length > 1048576,
      exit_code:result.exitCode, writes:await changes()});
  } catch (_) {
    send({kind:"failed"});
  } finally {
    running = false;
  }
};
