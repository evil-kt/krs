#![feature(rustc_private)]
#![forbid(unsafe_code)]

extern crate rustc_abi;
extern crate rustc_ast;
extern crate rustc_driver;
extern crate rustc_hir;
extern crate rustc_interface;
extern crate rustc_middle;
extern crate rustc_parse;
extern crate rustc_span;
extern crate rustc_trait_selection;

mod debug;
mod projection;

use rustc_driver::{Callbacks, Compilation};
use rustc_interface::interface;
use rustc_middle::ty::TyCtxt;
use rustc_parse::lexer::StripTokens;
use rustc_span::{FileName, Symbol};
use serde_json::{Value, json};
use std::{
    env, fs, io,
    path::{Path, PathBuf},
    process::{Command, ExitCode},
};

fn load(path: &Path) -> io::Result<Value> {
    Ok(serde_json::from_slice(&fs::read(path)?)?)
}

enum Phase {
    Collect(Option<Result<Value, String>>),
    Compile(Value),
}

struct Inject {
    source: String,
    phase: Phase,
    selection: projection::Selection,
    uses: Value,
    debug: Option<Value>,
}

impl Callbacks for Inject {
    fn config(&mut self, config: &mut interface::Config) {
        if matches!(self.phase, Phase::Collect(_)) {
            config.opts.incremental = None;
        }
    }

    fn after_crate_root_parsing(
        &mut self,
        compiler: &interface::Compiler,
        krate: &mut rustc_ast::Crate,
    ) -> Compilation {
        let probe = matches!(self.phase, Phase::Collect(_));
        let sess = &compiler.sess;
        let name = FileName::Custom(if probe { "krs-outline" } else { "krs-module" }.into());
        let mut parser = rustc_parse::new_parser_from_source_str(
            &sess.psess,
            name,
            std::mem::take(&mut self.source),
            StripTokens::Nothing,
        )
        .unwrap_or_else(|errors| {
            for error in errors {
                error.emit();
            }
            sess.dcx().fatal("invalid krs projection")
        });
        let mut module = parser
            .parse_crate_mod()
            .unwrap_or_else(|error| error.emit_fatal());
        if let Some(locations) = &self.debug {
            debug::remap(sess.source_map(), &mut module, locations);
        }
        krate.items.extend(module.items);
        if !probe {
            // Cargo must invalidate this unit even when only a .kt file changed.
            let key = "KRS_AST_INPUT";
            sess.env_depinfo.lock().insert((
                Symbol::intern(key),
                Some(Symbol::intern(&env::var(key).unwrap())),
            ));
        }
        Compilation::Continue
    }

    fn after_expansion<'tcx>(&mut self, _: &interface::Compiler, tcx: TyCtxt<'tcx>) -> Compilation {
        match &mut self.phase {
            Phase::Collect(result) => {
                *result = Some(projection::collect(tcx, &self.selection));
                if matches!(result, Some(Ok(_))) {
                    self.uses = projection::kotlin_uses(tcx);
                }
                // Stop before writing dep-info, type checking bodies or generating code.
                Compilation::Stop
            }
            Phase::Compile(expected) => {
                // A procedural macro or a source edit may change the surface
                // between sessions. Never validate Kotlin against a stale one.
                match projection::collect(tcx, &self.selection) {
                    Ok(actual) if actual == *expected => Compilation::Continue,
                    Ok(_) => tcx
                        .dcx()
                        .fatal("KRS-AST: native declarations changed between sessions"),
                    Err(reason) => tcx.dcx().fatal(reason),
                }
            }
        }
    }
}

fn compile(args: &[String], callbacks: &mut Inject) -> ExitCode {
    rustc_driver::catch_with_exit_code(|| rustc_driver::compiler_entrypoint(args, callbacks))
}

fn main() -> Result<ExitCode, Box<dyn std::error::Error>> {
    // Cargo supplies the actual rustc executable as argv[1]. Only intercept
    // the selected crate root, never dependency builds, build scripts or probes.
    let mut args: Vec<String> = env::args().skip(1).collect();
    let roots: std::collections::BTreeMap<PathBuf, PathBuf> =
        if let Ok(index) = env::var("KRS_AST_WORKSPACE") {
            serde_json::from_str(&index)?
        } else {
            std::collections::BTreeMap::from([(
                PathBuf::from(env::var_os("KRS_AST_CRATE").ok_or("missing KRS_AST_CRATE")?),
                PathBuf::from(env::var_os("KRS_AST_DIR").ok_or("missing KRS_AST_DIR")?),
            )])
        };
    let Some(base) = args
        .iter()
        .filter(|s| s.ends_with(".rs"))
        .find_map(|s| roots.get(&fs::canonicalize(s).ok()?))
    else {
        let status = Command::new(&args[0]).args(&args[1..]).status()?;
        return Ok(ExitCode::from(status.code().unwrap_or(1) as u8));
    };
    if !args
        .iter()
        .any(|s| s == "--sysroot" || s.starts_with("--sysroot="))
    {
        args.extend(["--sysroot".into(), env!("KRS_SYSROOT").into()]);
    }
    let test = args.iter().any(|s| s == "--test");
    let out = base.join(if test { "test" } else { "lib" });
    fs::create_dir_all(&out)?;
    let mut data = load(&base.join("outline.json"))?;
    let exports = &data["exports"];
    let mut source = String::from("#[allow(dead_code, non_snake_case)] pub mod kotlin {\n");
    for export in exports.as_array().ok_or("missing Kotlin declarations")? {
        let name = export["rust"].as_str().ok_or("invalid export")?;
        // Name-resolution witnesses only. We do not guess any borrow modes.
        source.push_str(&format!("pub fn {name}() {{}}\n"));
    }
    let selection = projection::Selection::read(&data, &args);
    for iface in data["interfaces"].as_array().unwrap() {
        let ty = |s: &Value| match s.as_str().unwrap() {
            "Int" => "i32",
            "Long" => "i64",
            "Boolean" => "bool",
            "Unit" => "()",
            _ => unreachable!(),
        };
        source.push_str(&format!("pub trait {} {{", iface["name"].as_str().unwrap()));
        for method in iface["methods"].as_array().unwrap() {
            source.push_str(&format!("fn {}(&self", method["name"].as_str().unwrap()));
            for (i, t) in method["parameters"].as_array().unwrap().iter().enumerate() {
                source.push_str(&format!(", p{i}: {}", ty(t)));
            }
            source.push_str(&format!(") -> {};", ty(&method["output"])));
        }
        source.push_str("}\n");
    }
    for record in data["records"].as_object().unwrap().values() {
        source.push_str(&format!(
            "pub struct {} {{",
            record["name"].as_str().unwrap()
        ));
        for (name, t) in record["fields"].as_object().unwrap() {
            source.push_str(&format!("pub {name}: {},", t.as_str().unwrap()));
        }
        source.push_str("}\n");
    }
    source.push_str(data["modules"].as_str().unwrap_or_default());
    source.push('}');
    source.push_str(&selection.imports());
    let mut first = Inject {
        source,
        phase: Phase::Collect(None),
        selection: selection.clone(),
        uses: Value::Null,
        debug: None,
    };
    let status = compile(&args, &mut first);
    if status != ExitCode::SUCCESS {
        return Ok(status);
    }
    let Phase::Collect(Some(result)) = first.phase else {
        return Err("rustc skipped declaration collection".into());
    };
    let contract = result.map_err(|reason| format!("KRS-AST: {reason}"))?;
    let exports = exports.clone();
    data["contract"] = contract.clone();
    data["contract"]["exports"] = exports;
    data["contract"]["records"] = data["records"].clone();
    data["contract"]["interfaces"] = data["interfaces"].clone();
    data["contract"]["modules"] = data["modules"].clone();
    data["kotlinUses"] = first.uses;
    data["environment"]["rustcArgs"] = json!(args);
    let input = out.join("krs-request.json");
    fs::write(&input, serde_json::to_vec(&data)?)?;
    let status = Command::new(env::var_os("KRS_JAVA").ok_or("missing KRS_JAVA")?)
        .arg("-cp")
        .arg(env::var_os("KRS_CLASSPATH").ok_or("missing KRS_CLASSPATH")?)
        .args(["dev.evilkt.krs.cli.MainKt", "cargo-emit"])
        .arg(input)
        .status()?;
    if !status.success() {
        return Ok(ExitCode::FAILURE);
    }
    let mut result = load(&out.join("krs-cache.json"))?;
    let source = result["rust"]["text"]
        .take()
        .as_str()
        .ok_or("missing Kotlin implementation")?
        .to_owned();
    let mut second = Inject {
        source: source + &selection.imports(),
        phase: Phase::Compile(contract),
        selection,
        uses: Value::Null,
        debug: (env::var("KRS_DEBUG_SPANS").as_deref() == Ok("1")).then_some(result),
    };
    Ok(compile(&args, &mut second))
}
