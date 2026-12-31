//! Read only declaration queries. Probe functions deliberately have no usable signature.
use rustc_abi::ExternAbi;
use rustc_hir::{def::DefKind, def_id::DefId};
use rustc_middle::ty::{self, Ty, TyCtxt};
use rustc_span::sym;
use rustc_trait_selection::infer::TyCtxtInferExt;
use rustc_trait_selection::traits::type_known_to_meet_bound_modulo_regions;
use serde_json::{Value, json};
use std::{
    collections::{HashMap, HashSet},
    fs,
};

#[derive(Clone)]
pub struct Selection {
    names: HashSet<String>,
    exported: HashMap<String, String>,
    pub paths: Vec<String>,
}

impl Selection {
    pub fn read(data: &Value, args: &[String]) -> Self {
        let external: HashSet<_> = args
            .windows(2)
            .filter(|w| w[0] == "--extern")
            .map(|w| w[1].split('=').next().unwrap())
            .collect();
        let names = data["uses"]
            .as_array()
            .unwrap()
            .iter()
            .map(|v| v.as_str().unwrap().to_owned())
            .collect();
        let exported = data["records"]
            .as_object()
            .unwrap()
            .iter()
            .map(|(k, v)| (v["name"].as_str().unwrap().to_owned(), k.clone()))
            .collect();
        let paths = data["imports"]
            .as_array()
            .unwrap()
            .iter()
            .filter_map(|raw| {
                let p = raw.as_str()?;
                let (root, _) = p.split_once("::")?;
                if !p.split("::").all(|s| {
                    !s.is_empty() && s.chars().all(|c| c.is_ascii_alphanumeric() || c == '_')
                }) {
                    return None;
                }
                Some(if external.contains(root) || root == "std" {
                    p.to_string()
                } else {
                    format!("crate::{p}")
                })
            })
            .collect();
        Self {
            names,
            exported,
            paths,
        }
    }
    pub fn imports(&self) -> String {
        let mut text = String::from("#[allow(unused_imports)] mod __krs_imports {");
        for (i, path) in self.paths.iter().enumerate() {
            text.push_str(&format!("pub(crate) use {path} as item{i};"));
        }
        text.push('}');
        text
    }
}

struct Record {
    name: String,
    path: String,
    copy: bool,
}

type Records = HashMap<DefId, Record>;

// Resolve module parents from the compiler rather than parsing display paths.
fn path(tcx: TyCtxt<'_>, id: DefId) -> Option<String> {
    let mut parts = vec![tcx.item_name(id).to_string()];
    let mut parent = tcx.parent(id);
    while !parent.is_crate_root() {
        if tcx.def_kind(parent) != DefKind::Mod {
            return None;
        }
        parts.push(tcx.item_name(parent).to_string());
        parent = tcx.parent(parent);
    }
    if parts.last()?.as_str() == "kotlin" {
        return None;
    }
    parts.reverse();
    Some(format!("crate::{}", parts.join("::")))
}

fn origin(tcx: TyCtxt<'_>, id: DefId) -> Option<Value> {
    let span = tcx.def_ident_span(id)?;
    source_range(tcx, span, tcx.item_name(id).as_str())
}

fn source_range(tcx: TyCtxt<'_>, span: rustc_span::Span, expected: &str) -> Option<Value> {
    let file = tcx.sess.source_map().lookup_source_file(span.lo());
    let path = file.name.clone().into_local_path()?.canonicalize().ok()?;
    let text = fs::read_to_string(&path).ok()?;
    let start = file.original_relative_byte_pos(span.lo()).0 as usize;
    let end = file.original_relative_byte_pos(span.hi()).0 as usize;
    if text.get(start..end)? != expected {
        return None;
    }
    Some(
        json!({"path":path, "start":text[..start].encode_utf16().count(), "end":text[..end].encode_utf16().count()}),
    )
}

// Follow resolved HIR paths, including ordinary use imports. Do not infer
// references from tokens in comments or from another module's same-named item.
pub fn kotlin_uses(tcx: TyCtxt<'_>) -> Value {
    use rustc_hir::{
        HirId, Path,
        intravisit::{Visitor, walk_path},
    };
    struct Uses<'tcx> {
        tcx: TyCtxt<'tcx>,
        sites: Vec<Value>,
    }
    impl<'tcx> Visitor<'tcx> for Uses<'tcx> {
        fn visit_path(&mut self, path: &Path<'tcx>, id: HirId) {
            if let Some(target) = path.res.opt_def_id()
                && target.is_local()
                && self.tcx.def_kind(target) == DefKind::Fn
                && self.tcx.def_kind(self.tcx.parent(target)) == DefKind::Mod
                && !self.tcx.parent(target).is_crate_root()
                && self.tcx.item_name(self.tcx.parent(target)).as_str() == "kotlin"
                && let Some(segment) = path.segments.last()
                && let Some(site) =
                    source_range(self.tcx, segment.ident.span, segment.ident.name.as_str())
            {
                self.sites
                    .push(json!({"use":site, "export":self.tcx.item_name(target).to_string()}));
            }
            walk_path(self, path);
            let _ = id;
        }
    }
    let mut uses = Uses {
        tcx,
        sites: Vec::new(),
    };
    for id in tcx.hir_body_owners() {
        uses.visit_body(tcx.hir_body_owned_by(id));
    }
    json!(uses.sites)
}

fn symbol(tcx: TyCtxt<'_>, id: DefId, path: &str) -> Value {
    let mut item = json!({"name":tcx.item_name(id).to_string(), "path":path});
    if let Some(span) = origin(tcx, id) {
        item["origin"] = span;
    }
    item
}

fn scalar(t: Ty<'_>) -> Option<&'static str> {
    match t.kind() {
        ty::Int(ty::IntTy::I32) => Some("Int"),
        ty::Int(ty::IntTy::I64) => Some("Long"),
        ty::Bool => Some("Boolean"),
        ty::Char => Some("Char"),
        ty::Float(ty::FloatTy::F64) => Some("Double"),
        _ => None,
    }
}

fn project<'tcx>(
    tcx: TyCtxt<'tcx>,
    t: Ty<'tcx>,
    records: &Records,
) -> Result<(Value, Option<ty::Region<'tcx>>), String> {
    let (base, region, mode) = match t.kind() {
        ty::Ref(r, elem, mutability) => {
            let mode = match (r.kind(), mutability.is_mut()) {
                (ty::ReStatic, true) => return Err("static mutable reference".into()),
                (ty::ReStatic, false) => "STATIC",
                (_, true) => "MUT",
                _ => "READ",
            };
            (elem, Some(r), mode)
        }
        _ => (t, None, "COPY"),
    };
    if let ty::Adt(def, args) = base.kind()
        && !records.contains_key(&def.did())
    {
        let id = def.did();
        let owned = if region.is_none() { "MOVE" } else { mode };
        let child = |i| -> Result<(String, bool), String> {
            let (v, loan) = project(tcx, args.type_at(i), records)?;
            if loan.is_some() {
                return Err(format!(
                    "borrowed element of {t} needs an explicit lifetime"
                ));
            }
            Ok((v["type"].as_str().unwrap().to_owned(), v["mode"] == "COPY"))
        };
        let (name, pass) = if tcx.is_diagnostic_item(sym::String, id) {
            ("RustString".into(), owned)
        } else if tcx.is_diagnostic_item(sym::Option, id) {
            let (elem, copy) = child(0)?;
            if elem.ends_with('?') || elem == "Unit" {
                return Err(format!("lossy Option: {t}"));
            }
            (format!("{elem}?"), if copy { mode } else { owned })
        } else if tcx.is_diagnostic_item(sym::Vec, id) {
            let elem = child(0)?.0;
            (
                if elem == "Int" {
                    "IntArray".into()
                } else {
                    format!("MutableList<{elem}>")
                },
                owned,
            )
        } else if def.is_box() {
            (format!("RustBox<{}>", child(0)?.0), owned)
        } else if tcx.is_diagnostic_item(sym::Result, id)
            || tcx.is_diagnostic_item(sym::HashMap, id)
        {
            let head = if tcx.is_diagnostic_item(sym::Result, id) {
                "RustResult"
            } else {
                "RustMap"
            };
            (format!("{head}<{},{}>", child(0)?.0, child(1)?.0), owned)
        } else {
            return Err(format!("unsupported Rust type {t}"));
        };
        return Ok((json!({"type":name,"mode":pass}), region));
    }
    let (name, mode) = match base.kind() {
        ty::Slice(element) if region.is_some() && scalar(element) == Some("Int") => {
            ("IntArray", mode)
        }
        ty::Param(p) if p.index == 0 => ("T", mode),
        ty::Tuple(ts) if ts.is_empty() && region.is_none() => ("Unit", "COPY"),
        ty::Str if matches!(mode, "READ" | "STATIC") => ("String", mode),
        ty::Adt(def, _) if records.contains_key(&def.did()) => {
            let record = &records[&def.did()];
            (
                record.name.as_str(),
                if region.is_none() && !record.copy {
                    "MOVE"
                } else {
                    mode
                },
            )
        }
        _ => (
            scalar(base).ok_or_else(|| format!("unsupported Rust type {t}"))?,
            mode,
        ),
    };
    Ok((json!({"type":name,"mode":mode}), region))
}

fn function(
    tcx: TyCtxt<'_>,
    id: DefId,
    path: &str,
    method: bool,
    records: &Records,
) -> Result<Value, String> {
    let generics = tcx.generics_of(id);
    let params = generics
        .own_params
        .iter()
        .filter(|p| p.kind.is_ty_or_const())
        .count();
    if generics.parent_count != 0 || params > 1 {
        return Err(format!("{path}: generic parameters require specialization"));
    }
    let sig = tcx.fn_sig(id).instantiate_identity().skip_binder();
    if sig.safety().is_unsafe() || sig.c_variadic() || sig.abi() != ExternAbi::Rust {
        return Err(format!("{path}: expected a safe Rust function"));
    }
    let mut item = symbol(tcx, id, path);
    if params == 1 {
        let copy = tcx.lang_items().copy_trait();
        let proven=tcx.clauses_of(id).clauses.iter().any(|(clause,_)| {
            matches!(clause.kind().skip_binder(), ty::ClauseKind::Trait(tr) if Some(tr.trait_ref.def_id)==copy)
        });
        let callable = tcx.clauses_of(id).clauses.iter().find_map(|(c, _)| {
            let ty::ClauseKind::Trait(tr) = c.kind().skip_binder() else {
                return None;
            };
            let kind = tcx.fn_trait_kind_from_def_id(tr.trait_ref.def_id)?;
            let ty::Tuple(inputs) = tr.trait_ref.args.type_at(1).kind() else {
                return None;
            };
            if inputs.len() != 1 || scalar(inputs[0]) != Some("Int") {
                return None;
            }
            Some(format!("{kind:?}"))
        });
        if let Some(kind) = callable {
            item["callback"] = json!(kind);
        } else if proven {
            item["generic"] = json!(true);
        } else {
            return Err(format!("{path}: expected T: Copy or an i32 callback"));
        }
    }
    let asynchronous = tcx.asyncness(id).is_async();
    if asynchronous {
        item["async"] = json!(true);
    }
    item["rust"] = item["name"].clone();
    let mut parameters = vec![];
    let mut loans = vec![];
    for (i, input) in sig.inputs().iter().enumerate() {
        let (mut p, region) = project(tcx, *input, records).map_err(|e| format!("{path}: {e}"))?;
        if p["type"] == "T" && item.get("callback").is_some() {
            if region.is_some() {
                return Err(format!("{path}: expected a by-value callback"));
            }
            p = json!({"type":"IntCallback","mode":"MOVE"});
        }
        if let Some(r) = region {
            loans.push((i, r));
        }
        if i == 0 && method {
            item["receiver"] = p;
        } else {
            parameters.push(p);
        }
    }
    let output = if asynchronous {
        tcx.get_impl_future_output_ty(sig.output())
            .ok_or_else(|| format!("{path}: unresolved Future::Output"))?
    } else {
        sig.output()
    };
    if let ty::Ref(_, base, _) = output.kind()
        && (base.is_slice() || asynchronous)
    {
        return Err(format!("{path}: unsupported borrowed return"));
    }
    let (mut result, region) = project(tcx, output, records).map_err(|e| format!("{path}: {e}"))?;
    if let Some(r) = region.filter(|_| result["mode"] != "STATIC") {
        let sources: Vec<_> = loans.into_iter().filter(|(_, input)| *input == r).collect();
        if sources.len() != 1 {
            return Err(format!(
                "{path}: borrowed result needs exactly one input lifetime"
            ));
        }
        result["from"] = json!(sources[0].0);
    }
    item["parameters"] = json!(parameters);
    item["result"] = result;
    Ok(item)
}

fn trait_shape(tcx: TyCtxt<'_>, id: DefId, path: &str) -> Result<Value, String> {
    let mut result = symbol(tcx, id, path);
    let mut methods = vec![];
    for item in tcx.associated_items(id).in_definition_order() {
        if item.is_type() && !item.is_impl_trait_in_trait() {
            if result.get("associated").is_some() {
                return Err(format!("{path}: only one associated output is supported"));
            }
            result["associated"] = json!(item.name().to_string());
        }
        if !item.is_method() {
            continue;
        }
        let sig = tcx.fn_sig(item.def_id).instantiate_identity().skip_binder();
        let Some(receiver) = sig.inputs().first() else {
            continue;
        };
        let ty::Ref(_, _, mutability) = receiver.kind() else {
            return Err(format!("{path}: expected &self or &mut self"));
        };
        let params = sig
            .inputs()
            .iter()
            .skip(1)
            .map(|t| scalar(*t).ok_or_else(|| format!("{path}: unsupported method parameter {t}")))
            .collect::<Result<Vec<_>, _>>()?;
        let output = match sig.output().kind() {
            ty::Tuple(fields) if fields.is_empty() => "Unit",
            ty::Alias(_, _) => "Output",
            _ => {
                scalar(sig.output()).ok_or_else(|| format!("{path}: unsupported method output"))?
            }
        };
        methods.push(json!({"name":item.name().to_string(),"mutable":mutability.is_mut(),"parameters":params,"output":output}));
    }
    result["methods"] = json!(methods);
    Ok(result)
}

pub fn collect(tcx: TyCtxt<'_>, selection: &Selection) -> Result<Value, String> {
    let mut traits = vec![];
    let mut records = Records::new();
    let mut types = vec![];
    let mut functions = vec![];
    let mut items = vec![];
    let mut explicit = HashMap::new();
    for item in tcx.hir_free_items() {
        let id = item.owner_id.def_id;
        if tcx.def_kind(id) == DefKind::Mod
            && tcx.item_name(id.to_def_id()).as_str() == "__krs_imports"
        {
            for child in tcx.module_children_local(id) {
                let Some(d) = child.res.opt_def_id() else {
                    continue;
                };
                let Some(i) = child
                    .ident
                    .name
                    .as_str()
                    .strip_prefix("item")
                    .and_then(|s| s.parse::<usize>().ok())
                else {
                    continue;
                };
                if matches!(
                    tcx.def_kind(d),
                    DefKind::Fn | DefKind::Struct | DefKind::Trait
                ) {
                    explicit.insert(d, selection.paths[i].clone());
                }
            }
        }
    }
    // The test harness synthesizes a public entry point returning test::ExitCode.
    let entry = tcx.entry_fn(()).map(|(id, _)| id);
    let candidates = tcx
        .hir_free_items()
        .map(|item| item.owner_id.to_def_id())
        .chain(explicit.keys().copied().filter(|d| !d.is_local()));
    for id in candidates {
        if Some(id) == entry
            || !matches!(
                tcx.def_kind(id),
                DefKind::Struct | DefKind::Fn | DefKind::Trait
            )
            || !tcx.visibility(id).is_public()
        {
            continue;
        }
        let name = tcx.item_name(id).to_string();
        let Some(path) = explicit.get(&id).cloned().or_else(|| path(tcx, id)) else {
            if tcx.def_kind(id) == DefKind::Struct
                && let Some(kotlin) = selection.exported.get(&name)
            {
                records.insert(
                    id,
                    Record {
                        name: kotlin.clone(),
                        path: format!("crate::kotlin::{name}"),
                        copy: false,
                    },
                );
            }
            continue;
        };
        if !explicit.contains_key(&id)
            && !selection.names.contains(&name)
            && (tcx.def_kind(id) != DefKind::Struct || tcx.generics_of(id).count() != 0)
        {
            continue;
        }
        if tcx.def_kind(id) == DefKind::Trait {
            traits.push(trait_shape(tcx, id, &path)?);
            continue;
        }
        if tcx.def_kind(id) == DefKind::Struct {
            if tcx.generics_of(id).count() != 0 {
                return Err(format!("{path}: generic structs are unsupported"));
            }
            let t = tcx.type_of(id).instantiate_identity().skip_norm_wip();
            let copy = tcx.type_is_copy_modulo_regions(ty::TypingEnv::fully_monomorphized(), t);
            let mut record = symbol(tcx, id, &path);
            if explicit.contains_key(&id)
                && let Some((module, _)) = path
                    .strip_prefix("crate::")
                    .unwrap_or(&path)
                    .rsplit_once("::")
            {
                record["module"] = json!(module.replace("::", "."));
            }
            record["kind"] = json!(if copy { "COPY" } else { "OWNED" });
            let (infcx, env) = tcx
                .infer_ctxt()
                .build_with_typing_env(ty::TypingEnv::fully_monomorphized());
            let proves = |bound| type_known_to_meet_bound_modulo_regions(&infcx, env, t, bound);
            record["send"] = json!(tcx.get_diagnostic_item(sym::Send).is_some_and(proves));
            record["sync"] = json!(tcx.lang_items().sync_trait().is_some_and(proves));
            types.push(record);
            records.insert(
                id,
                Record {
                    name: tcx.item_name(id).to_string(),
                    path: path.clone(),
                    copy,
                },
            );
        }
        items.push((id, path));
    }
    for (id, path) in items {
        let Some(record) = records.get(&id) else {
            let mut entry = function(tcx, id, &path, false, &records)?;
            if explicit.contains_key(&id) {
                let public = path.strip_prefix("crate::").unwrap_or(&path);
                if let Some((module, name)) = public.rsplit_once("::") {
                    entry["module"] = json!(module.replace("::", "."));
                    entry["name"] = json!(name);
                    entry["rust"] = json!(name);
                }
            }
            functions.push(entry);
            continue;
        };
        let def = tcx.adt_def(id);
        let mut fields = vec![];
        for field in def.all_fields().filter(|f| f.vis.is_public()) {
            if field
                .name
                .as_str()
                .starts_with(|c: char| c.is_ascii_digit())
            {
                continue;
            }
            let ty = tcx
                .type_of(field.did)
                .instantiate_identity()
                .skip_norm_wip();
            let Some(kt) = scalar(ty) else { continue };
            let mut attr = symbol(tcx, field.did, &format!("{}::{}", record.path, field.name));
            attr["field"] = json!(true);
            attr["rust"] = attr["name"].clone();
            attr["receiver"] = json!({"type":record.name,"mode":"READ"});
            attr["parameters"] = json!([]);
            attr["result"] = json!({"type":kt,"mode":"COPY"});
            fields.push(json!({"name":field.name.to_string(),"type":kt}));
            functions.push(attr);
        }
        if !fields.is_empty()
            && fields.len() == def.all_fields().count()
            && !def.is_variant_list_non_exhaustive()
        {
            let ty = types.iter_mut().find(|v| v["path"] == path).unwrap();
            ty["constructor"] = json!(fields);
        }
        for &imp in tcx.inherent_impls(id) {
            for method in tcx.associated_items(imp).in_definition_order() {
                if !method.is_method()
                    || !tcx.visibility(method.def_id).is_public()
                    || !selection.names.contains(method.name().as_str())
                {
                    continue;
                }
                let target = format!("{}::{}", record.path, method.name());
                functions.push(function(tcx, method.def_id, &target, true, &records)?);
            }
        }
    }
    if functions
        .iter()
        .any(|f| f.to_string().contains("RustString"))
    {
        types.push(json!({"name":"RustString","path":"std::string::String","kind":"OWNED","send":true,"sync":true}));
    }
    // Keep adapter numbers stable for equivalent query results.
    functions.sort_by(|a, b| a["path"].as_str().cmp(&b["path"].as_str()));
    types.sort_by(|a, b| a["path"].as_str().cmp(&b["path"].as_str()));
    traits.sort_by(|a, b| a["path"].as_str().cmp(&b["path"].as_str()));
    Ok(
        json!({"types":types, "functions":functions, "traits":traits, "inferred":true, "package":"rust"}),
    )
}
