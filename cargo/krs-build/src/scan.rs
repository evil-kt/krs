use crate::{signature, watch};
use serde_json::{Value, json};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::{Path, PathBuf},
};
use syn::{Attribute, Item, Meta, Token, parse::Parser, punctuated::Punctuated};

pub(crate) type Flags = BTreeMap<String, String>;

fn condition(meta: &Meta, flags: &Flags, features: &BTreeSet<String>) -> bool {
    let name = meta
        .path()
        .get_ident()
        .expect("unsupported cfg predicate")
        .to_string();
    match meta {
        Meta::Path(_) => flags.contains_key(&name),
        Meta::NameValue(v) => {
            let syn::Expr::Lit(expr) = &v.value else {
                panic!("expected literal cfg value")
            };
            let syn::Lit::Str(value) = &expr.lit else {
                panic!("expected string cfg value")
            };
            if name == "feature" {
                return features.contains(&value.value());
            }
            flags
                .get(&name)
                .is_some_and(|s| s.split(',').any(|x| x == value.value()))
        }
        Meta::List(l) => {
            let args = Punctuated::<Meta, Token![,]>::parse_terminated
                .parse2(l.tokens.clone())
                .expect("cfg arguments");
            match name.as_str() {
                "all" => args.iter().all(|p| condition(p, flags, features)),
                "any" => args.iter().any(|p| condition(p, flags, features)),
                "not" if args.len() == 1 => !condition(&args[0], flags, features),
                _ => panic!("unsupported cfg {name}"),
            }
        }
    }
}

struct Module {
    path: PathBuf,
    items: Vec<Item>,
    text: String,
    features: BTreeSet<String>,
}
impl Module {
    fn parse(path: PathBuf, features: BTreeSet<String>) -> Self {
        watch(&path);
        let text =
            fs::read_to_string(&path).unwrap_or_else(|err| panic!("{}: {err}", path.display()));
        let items = syn::parse_file(&text)
            .unwrap_or_else(|err| panic!("{}: {err}", path.display()))
            .items;
        Module {
            path,
            items,
            text,
            features,
        }
    }
    fn active(&self, attrs: &[Attribute], flags: &Flags) -> bool {
        assert!(
            !attrs
                .iter()
                .any(|a| a.path().is_ident("cfg_attr") || a.path().is_ident("path")),
            "conditional attributes and alternate module paths are unsupported in {}",
            self.path.display()
        );
        attrs
            .iter()
            .filter(|a| a.path().is_ident("cfg"))
            .all(|a| condition(&a.parse_args().expect("cfg"), flags, &self.features))
    }
    fn origin(&self, name: &syn::Ident) -> Value {
        let span = name.span().byte_range();
        json!({"path":self.path,"start":self.text[..span.start].encode_utf16().count(),
               "end":self.text[..span.end].encode_utf16().count()})
    }
}

pub(crate) struct Bridge<'a> {
    meta: &'a Value,
    package: &'a Value,
    flags: &'a Flags,
    modules: BTreeMap<String, Module>,
}

impl<'a> Bridge<'a> {
    pub fn new(meta: &'a Value, package: &'a Value, flags: &'a Flags) -> Self {
        Self {
            meta,
            package,
            flags,
            modules: BTreeMap::new(),
        }
    }
    fn node(&self, id: &Value) -> &Value {
        self.meta["resolve"]["nodes"]
            .as_array()
            .unwrap()
            .iter()
            .find(|n| n["id"] == *id)
            .unwrap()
    }
    fn root(&self, name: &str) -> Module {
        let package = if name == "crate" {
            self.package
        } else {
            let node = self.node(&self.package["id"]);
            let dep = node["deps"]
                .as_array()
                .unwrap()
                .iter()
                .find(|d| {
                    d["name"] == name
                        && d["dep_kinds"]
                            .as_array()
                            .unwrap()
                            .iter()
                            .any(|v| v["kind"].is_null())
                })
                .unwrap_or_else(|| {
                    panic!("dependency '{name}' not enabled for the selected features and target")
                });
            self.meta["packages"]
                .as_array()
                .unwrap()
                .iter()
                .find(|p| p["id"] == dep["pkg"])
                .unwrap()
        };
        let features = self.node(&package["id"])["features"]
            .as_array()
            .unwrap()
            .iter()
            .map(|s| s.as_str().unwrap().to_owned())
            .collect();
        let targets = package["targets"].as_array().unwrap();
        let lib = targets
            .iter()
            .find(|t| {
                t["kind"].as_array().unwrap().iter().any(|v| {
                    matches!(
                        v.as_str(),
                        Some("lib" | "rlib" | "dylib" | "cdylib" | "staticlib")
                    )
                })
            })
            .or_else(|| targets.iter().find(|t| t["kind"][0] == "bin"))
            .expect("missing crate root");
        let path = PathBuf::from(lib["src_path"].as_str().unwrap());
        watch(Path::new(package["manifest_path"].as_str().unwrap()));
        Module::parse(path, features)
    }
    fn module(&mut self, path: &str) -> &Module {
        if !self.modules.contains_key(path) {
            let mut parts = path.split("::");
            let mut m = self.root(parts.next().unwrap());
            let mut dir = m.path.parent().unwrap().to_owned();
            for name in parts {
                let decl = m
                    .items
                    .iter()
                    .filter_map(|x| if let Item::Mod(d) = x { Some(d) } else { None })
                    .find(|d| d.ident == name && m.active(&d.attrs, self.flags))
                    .unwrap_or_else(|| panic!("no active module {path}"));
                if let Some((_, items)) = &decl.content {
                    m.items = items.clone();
                } else {
                    let file = dir.join(format!("{name}.rs"));
                    let path = if file.exists() {
                        file
                    } else {
                        dir.join(name).join("mod.rs")
                    };
                    m = Module::parse(path, m.features);
                }
                dir.push(name);
            }
            self.modules.insert(path.to_owned(), m);
        }
        &self.modules[path]
    }

    pub fn project(&mut self, config: &Value) -> Value {
        let mut types = signature::Types::new();
        let mut functions = vec![];
        let mut definitions = vec![];
        let empty = serde_json::Map::new();
        let imports = config.get("imports").map_or(&empty, |items| {
            items
                .as_object()
                .expect("package.metadata.krs.imports must be a table")
        });
        let flags = self.flags;
        // Resolve types before any method, even when the aliases sort in a different order.
        let mut declarations = Vec::new();
        for (alias, item) in imports {
            let path = item.as_str().expect("an import must be a Rust path");
            let base = path.split("::<").next().unwrap();
            let (scope, name) = base
                .rsplit_once("::")
                .expect("imports require a qualified path");
            let (parent, last) = scope.rsplit_once("::").unwrap_or(("", scope));
            // The owner segment is resolved against an actual active struct, not a naming convention.
            let method = !parent.is_empty() && {
                let m = self.module(parent);
                m.items.iter().any(
                    |i| matches!(i,Item::Struct(d) if d.ident==last && m.active(&d.attrs,flags)),
                )
            };
            let module = if method { parent } else { scope };
            let m = self.module(module);
            let mut found = 0;
            for item in &m.items {
                match item {
                    Item::Struct(d) if !method && d.ident == name && m.active(&d.attrs, flags) => {
                        assert!(
                            d.generics.params.is_empty(),
                            "generic record {path} needs an explicit representation"
                        );
                        let copy =
                            d.attrs
                                .iter()
                                .filter(|a| a.path().is_ident("derive"))
                                .any(|a| {
                                    a.parse_args_with(
                                        Punctuated::<syn::Path, Token![,]>::parse_terminated,
                                    )
                                    .unwrap()
                                    .iter()
                                    .any(|p| p.is_ident("Copy"))
                                });
                        let kind = if copy { "COPY" } else { "OWNED" };
                        types.register(path, alias, kind);
                        definitions.push(json!({"name":alias,"path":path,"kind":kind,"origin":m.origin(&d.ident)}));
                        found += 1;
                    }
                    Item::Fn(f) if !method && f.sig.ident == name && m.active(&f.attrs, flags) => {
                        declarations.push((
                            alias,
                            path,
                            module,
                            f.sig.clone(),
                            m.origin(&f.sig.ident),
                            None,
                        ));
                        found += 1;
                    }
                    Item::Impl(i) if method && i.trait_.is_none() && m.active(&i.attrs, flags) => {
                        let syn::Type::Path(owner) = &*i.self_ty else {
                            continue;
                        };
                        if !owner.path.is_ident(last) {
                            continue;
                        }
                        for member in &i.items {
                            let syn::ImplItem::Fn(f) = member else {
                                continue;
                            };
                            if f.sig.ident == name && m.active(&f.attrs, flags) {
                                declarations.push((
                                    alias,
                                    path,
                                    module,
                                    f.sig.clone(),
                                    m.origin(&f.sig.ident),
                                    Some(scope),
                                ));
                                found += 1;
                            }
                        }
                    }
                    _ => {}
                }
            }
            assert!(
                found == 1,
                "expected one active declaration for {path}, found {found}"
            );
        }
        for (alias, path, module, sig, origin, owner) in declarations {
            let mut f = types.signature(&sig, module, path, owner, false);
            f["name"] = json!(alias);
            f["path"] = json!(path);
            f["origin"] = origin;
            functions.push(f);
        }
        let mut exports = vec![];
        if let Some(records) = config["records"].as_object() {
            for name in records.values() {
                types.export_record(name["name"].as_str().expect("exported record name"));
            }
        }
        for (kotlin, entry) in config["exports"]
            .as_object()
            .expect("krs.exports table required")
        {
            let sig: syn::Signature =
                syn::parse_str(entry.as_str().unwrap()).expect("invalid Rust export signature");
            let mut f = types.signature(&sig, "", "", None, true);
            f["kotlin"] = json!(kotlin);
            exports.push(f);
        }
        if types.uses_string {
            definitions
                .push(json!({"name":"RustString","path":"std::string::String","kind":"OWNED","send":true,"sync":true}));
        }
        for (name, path) in &types.shared {
            let origin = definitions
                .iter()
                .find(|item| item["path"] == *path)
                .expect("Rc must wrap an imported struct")["origin"]
                .clone();
            definitions.push(json!({"name":name,"path":path,"kind":"RC","origin":origin}));
        }
        json!({"package":config["package"],"types":definitions,"functions":functions,
               "exports":exports,"records":config["records"]})
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_the_active_target_and_dependency_features_match() {
        let cfg = syn::parse_str(
            r#"all(feature="bonus",not(windows),any(target_pointer_width="64", target_pointer_width="32"))"#
        ).unwrap();
        let mut flags = Flags::from([("target_pointer_width".into(), "64".into())]);
        let features = BTreeSet::from(["bonus".into()]);
        assert!(condition(&cfg, &flags, &features));
        assert!(!condition(&cfg, &flags, &BTreeSet::new()));
        flags.insert("windows".into(), String::new());
        assert!(!condition(&cfg, &flags, &features));
        flags.clear();
        assert!(!condition(&cfg, &flags, &features));
    }
}
