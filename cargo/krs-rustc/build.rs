use std::process::Command;

fn main() {
    let output = Command::new(std::env::var_os("RUSTC").unwrap())
        .args(["--print", "sysroot"])
        .output()
        .unwrap();
    assert!(output.status.success());
    let sysroot = String::from_utf8(output.stdout).unwrap();
    println!("cargo::rustc-env=KRS_SYSROOT={}", sysroot.trim());
    #[cfg(unix)]
    println!("cargo::rustc-link-arg=-Wl,-rpath,{}/lib", sysroot.trim());
    println!("cargo::rerun-if-changed=rust-toolchain.toml");
}
