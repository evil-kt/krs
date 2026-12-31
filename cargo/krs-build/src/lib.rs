#![forbid(unsafe_code)]
//! Cargo build-script entry. Only this process knows the effective target cfg.
mod scan;
mod signature;

use serde_json::{Value, json};
use std::{
    env, fs,
    path::{Path, PathBuf},
    process::Command,
};

fn checked(cmd: &mut Command) -> String {
    let output = cmd.output().expect("cannot run Cargo tool");
    assert!(
        output.status.success(),
        "{}",
        String::from_utf8_lossy(&output.stderr)
    );
    String::from_utf8(output.stdout).expect("UTF-8 command output")
}

fn metadata(manifest: &Path, flags: &[&str]) -> Value {
    let mut cmd = Command::new(env::var_os("CARGO").unwrap());
    cmd.args([
        "metadata",
        "--format-version",
        "1",
        "--locked",
        "--offline",
        "--manifest-path",
    ])
    .arg(manifest)
    .args(flags);
    serde_json::from_str(&checked(&mut cmd)).expect("invalid Cargo metadata")
}

fn package<'a>(meta: &'a Value, manifest: &Path) -> &'a Value {
    meta["packages"]
        .as_array()
        .unwrap()
        .iter()
        .find(|p| Path::new(p["manifest_path"].as_str().unwrap()) == manifest)
        .expect("current Cargo package missing")
}

fn watch(path: &Path) {
    println!("cargo::rerun-if-changed={}", path.display());
}

fn compiler() -> Command {
    if let Some(cp) = env::var_os("KRS_CLASSPATH") {
        let mut cmd = Command::new(env::var_os("KRS_JAVA").unwrap_or("java".into()));
        cmd.arg("-cp").arg(cp).arg("dev.evilkt.krs.cli.MainKt");
        return cmd;
    }
    let bin = env::var_os("KRS").map(PathBuf::from).unwrap_or_else(|| {
        let local =
            Path::new(env!("CARGO_MANIFEST_DIR")).join("../../compiler/build/install/krs/bin/krs");
        if local.exists() {
            local
        } else {
            PathBuf::from("krs")
        }
    });
    if bin.exists() {
        watch(&bin);
        if let Some(lib) = bin
            .parent()
            .and_then(Path::parent)
            .map(|p| p.join("lib"))
            .filter(|p| p.is_dir())
        {
            watch(&lib);
        }
    }
    Command::new(bin)
}

/// Called by the consumer's build.rs. The generated module lives under OUT_DIR.
pub fn compile() {
    if let Some(file) = env::var_os("KRS_STDLIB") {
        watch(Path::new(&file));
    }
    for var in [
        "KRS_STDLIB",
        "KRS_CAPABILITY",
        "KRS",
        "KRS_JAVA",
        "KRS_CLASSPATH",
        "KRS_COMPILER_ID",
        "KRS_REBUILD",
    ] {
        println!("cargo::rerun-if-env-changed={var}");
    }
    let root = PathBuf::from(env::var_os("CARGO_MANIFEST_DIR").unwrap())
        .canonicalize()
        .unwrap();
    let out = PathBuf::from(env::var_os("OUT_DIR").unwrap());
    let manifest = root.join("Cargo.toml");
    watch(&manifest);
    let target = env::var("TARGET").unwrap();
    let local = metadata(&manifest, &["--no-deps"]);
    let info = package(&local, &manifest);
    let features = info["features"]
        .as_object()
        .unwrap()
        .keys()
        .filter(|f| {
            env::var_os(format!(
                "CARGO_FEATURE_{}",
                f.replace('-', "_").to_uppercase()
            ))
            .is_some()
        })
        .cloned()
        .collect::<Vec<_>>();
    let names = features.join(",");
    let mut options = vec!["--no-default-features", "--filter-platform", &target];
    if !names.is_empty() {
        options.extend(["--features", &names]);
    }
    let meta = metadata(&manifest, &options);
    let pkg = package(&meta, &manifest);
    let config = &pkg["metadata"]["krs"];
    let mut roots = vec![];
    for path in config["sources"]
        .as_array()
        .expect("package.metadata.krs.sources must list Kotlin roots")
    {
        let path = root
            .join(path.as_str().unwrap())
            .canonicalize()
            .expect("Kotlin source root");
        watch(&path);
        roots.push(path);
    }
    let lock = Path::new(meta["workspace_root"].as_str().unwrap()).join("Cargo.lock");
    if lock.exists() {
        watch(&lock);
    }
    let cfg = env::vars()
        .filter_map(|(k, v)| {
            k.strip_prefix("CARGO_CFG_")
                .map(|name| (name.to_lowercase(), v))
        })
        .collect::<std::collections::BTreeMap<_, _>>();
    let mut bridge = scan::Bridge::new(&meta, pkg, &cfg);
    let contract = bridge.project(config);
    let request = json!({
        "version": 1, "root": root, "sources": roots, "contract": contract,
        "environment": {
            "package": pkg["id"], "edition":pkg["edition"], "target": target,
            "features": features, "cfg": cfg, "profile":env::var("PROFILE").unwrap(),
            "rustflags": env::var("CARGO_ENCODED_RUSTFLAGS").unwrap_or_default(),
            "rustc":checked(Command::new(env::var_os("RUSTC").unwrap()).arg("-vV")),
            "cargo":checked(Command::new(env::var_os("CARGO").unwrap()).arg("-V")),
            "resolved":meta["resolve"]["nodes"]
        }
    });
    let input = out.join("krs-request.json");
    fs::write(&input, serde_json::to_vec(&request).unwrap()).unwrap();
    let status = compiler()
        .arg("cargo-emit")
        .arg(input)
        .status()
        .expect("install krs or set KRS");
    if !status.success() {
        std::process::exit(1);
    }
}
