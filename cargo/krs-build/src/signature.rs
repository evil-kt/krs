use serde_json::{Value, json};
use std::collections::BTreeMap;
use syn::{
    FnArg, GenericArgument, GenericParam, PathArguments, ReturnType, Signature, Type,
    TypeParamBound,
};

#[derive(Default)]
pub(crate) struct Types {
    entries: BTreeMap<String, (String, String)>,
    pub uses_string: bool,
    pub shared: BTreeMap<String, String>,
}

fn scalar(name: &str) -> Option<&'static str> {
    match name {
        "i32" => Some("Int"),
        "i64" => Some("Long"),
        "bool" => Some("Boolean"),
        _ => None,
    }
}

impl Types {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn register(&mut self, path: &str, alias: &str, kind: &str) {
        assert!(
            self.entries
                .insert(path.into(), (alias.into(), kind.into()))
                .is_none(),
            "duplicate type {path}"
        );
    }
    pub fn export_record(&mut self, name: &str) {
        self.register(name, name, "OWNED")
    }
    fn value(
        &mut self,
        ty: &Type,
        scope: &str,
        sub: &BTreeMap<String, String>,
        owner: Option<&str>,
    ) -> (String, bool) {
        match ty {
            Type::Tuple(t) if t.elems.is_empty() => ("Unit".into(), true),
            Type::Path(p) if p.qself.is_none() => {
                let raw = p
                    .path
                    .segments
                    .iter()
                    .map(|s| s.ident.to_string())
                    .collect::<Vec<_>>()
                    .join("::");
                let name = sub.get(&raw).unwrap_or(&raw).as_str();
                let args = &p.path.segments.last().unwrap().arguments;
                if let PathArguments::AngleBracketed(g) = args {
                    assert_eq!(g.args.len(), 1, "one element type required for {name}");
                    let GenericArgument::Type(t) = g.args.first().unwrap() else {
                        panic!("expected element type")
                    };
                    let (elem, copy) = self.value(t, scope, sub, owner);
                    return match name {
                        "std::rc::Rc" => {
                            let path = self
                                .entries
                                .iter()
                                .find(|(_, (a, _))| a == &elem)
                                .unwrap_or_else(|| panic!("Rc requires a bound struct"))
                                .0
                                .clone();
                            let alias = format!("Rc{elem}");
                            self.shared.insert(alias.clone(), path);
                            (alias, false)
                        }
                        "Vec" | "std::vec::Vec" if elem == "Int" => ("IntArray".into(), false),
                        "Option" | "std::option::Option"
                            if elem != "Unit" && elem != "String" && !elem.ends_with('?') =>
                        {
                            (format!("{elem}?"), copy)
                        }
                        _ => panic!("unsupported Rust type {name}<{elem}>"),
                    };
                }
                if let Some(kt) = scalar(name) {
                    return (kt.into(), true);
                }
                if name == "str" {
                    return ("String".into(), false);
                }
                if name == "String" || name == "std::string::String" {
                    self.uses_string = true;
                    return ("RustString".into(), false);
                }
                let qualified = if name == "Self" {
                    owner.expect("Self outside an impl").to_string()
                } else if name.contains("::") || scope.is_empty() {
                    name.to_string()
                } else {
                    format!("{scope}::{name}")
                };
                let (alias, kind) = if scope.is_empty() {
                    self.entries.values().find(|(a, _)| a == name)
                } else {
                    self.entries.get(&qualified)
                }
                .unwrap_or_else(|| panic!("unbound Rust type {qualified}"));
                (alias.clone(), kind == "COPY")
            }
            _ => panic!("unsupported Rust type in {scope}"),
        }
    }

    fn project(
        &mut self,
        ty: &Type,
        scope: &str,
        sub: &BTreeMap<String, String>,
        owner: Option<&str>,
        imported_input: bool,
    ) -> (Value, Option<String>) {
        let (base, reference) = if let Type::Reference(r) = ty {
            (&*r.elem, Some(r))
        } else {
            (ty, None)
        };
        // A Vec can lend its buffer to an imported function. Never silently
        // replace a slice in the public facade (or a returned slice) with a Vec.
        let (name, copy) = if let Type::Slice(t) = base {
            let (element, _) = self.value(&t.elem, scope, sub, owner);
            assert!(
                imported_input && reference.is_some() && element == "Int",
                "only borrowed [i32] inputs to imported functions are supported"
            );
            ("IntArray".into(), false)
        } else {
            self.value(base, scope, sub, owner)
        };
        let life = reference.map(|r| {
            r.lifetime
                .as_ref()
                .map(|l| l.ident.to_string())
                .unwrap_or_default()
        });
        let mode = match reference {
            Some(r) if life.as_deref() == Some("static") => {
                assert!(r.mutability.is_none(), "static mut");
                "STATIC"
            }
            Some(r) if r.mutability.is_some() => "MUT",
            Some(_) => "READ",
            None if copy => "COPY",
            None => "MOVE",
        };
        (json!({"type":name,"mode":mode}), life)
    }

    pub fn signature(
        &mut self,
        sig: &Signature,
        scope: &str,
        path: &str,
        owner: Option<&str>,
        export: bool,
    ) -> Value {
        assert!(
            sig.unsafety.is_none()
                && sig.abi.is_none()
                && sig.variadic.is_none()
                && (!export || sig.constness.is_none())
                && sig.asyncness.is_none(),
            "{}: unsupported function ABI",
            sig.ident
        );
        let mut substitutions = BTreeMap::new();
        let concrete = path
            .split_once("::<")
            .map(|(_, s)| s.strip_suffix('>').expect("invalid specialization"));
        assert!(
            sig.generics.where_clause.is_none(),
            "where clauses require a full trait solver"
        );
        for param in &sig.generics.params {
            match param {
                GenericParam::Lifetime(l) if l.bounds.is_empty() => {}
                GenericParam::Type(t)
                    if !export
                        && t.bounds.len() == 1
                        && matches!(t.bounds.first(),Some(TypeParamBound::Trait(b)) if b.path.is_ident("Copy")) =>
                {
                    let s = concrete
                        .expect("specify ::<i32>, ::<i64> or ::<bool> for a Copy parameter");
                    assert!(
                        substitutions.is_empty() && scalar(s).is_some(),
                        "invalid Copy specialization"
                    );
                    substitutions.insert(t.ident.to_string(), s.to_string());
                }
                _ => panic!("unsupported generic constraints on {}", sig.ident),
            }
        }
        assert_eq!(
            concrete.is_some(),
            !substitutions.is_empty(),
            "unexpected type argument"
        );
        let mut parameters = vec![];
        let mut receiver = None;
        let mut refs = vec![];
        for (i, param) in sig.inputs.iter().enumerate() {
            let ty = match param {
                FnArg::Receiver(r) => {
                    assert!(owner.is_some() && r.colon_token.is_none() && r.attrs.is_empty());
                    &r.ty
                }
                FnArg::Typed(p) => {
                    assert!(p.attrs.is_empty(), "parameter attributes are unsupported");
                    &p.ty
                }
            };
            let (value, life) = self.project(ty, scope, &substitutions, owner, !export);
            if matches!(param, FnArg::Receiver(_)) {
                receiver = Some(value);
            } else {
                parameters.push(value);
            }
            if let Some(l) = life {
                refs.push((i, l));
            }
        }
        let (mut result, life) = match &sig.output {
            ReturnType::Default => (json!({"type":"Unit","mode":"COPY"}), None),
            ReturnType::Type(_, ty) => self.project(ty, scope, &substitutions, owner, false),
        };
        if let Some(lifetime) = life.filter(|n| n != "static") {
            let candidates = refs
                .iter()
                .filter(|(i, l)| {
                    if lifetime.is_empty() || lifetime == "_" {
                        receiver.is_none() || *i == 0
                    } else {
                        l == &lifetime
                    }
                })
                .collect::<Vec<_>>();
            assert!(
                candidates.len() == 1,
                "ambiguous return lifetime on {}",
                sig.ident
            );
            result["from"] = json!(candidates[0].0);
        }
        let mut data =
            json!({"rust":sig.ident.to_string(),"parameters":parameters,"result":result});
        if let Some(p) = receiver {
            data["receiver"] = p;
        }
        data
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn project(source: &str, path: &str, export: bool) -> Value {
        let mut types = Types::new();
        types.register("crate::Book", "Book", "OWNED");
        let signature = syn::parse_str(source).unwrap();
        types.signature(
            &signature,
            if export { "" } else { "crate" },
            path,
            None,
            export,
        )
    }

    #[test]
    fn return_lifetime_selects_input_by_name() {
        let f = project(
            "fn view<'a>(a: &Book, b: &'a Book) -> &'a str",
            "crate::view",
            false,
        );
        assert_eq!(f["result"], json!({"mode":"READ","type":"String","from":1}));
        let f = project("fn owned(b: &Book) -> String", "crate::owned", false);
        assert_eq!(f["result"], json!({"mode":"MOVE","type":"RustString"}));
    }

    #[test]
    fn copy_substitution_and_slice_input() {
        let f = project(
            "fn lookup<T: Copy>(xs: &[T]) -> Option<T>",
            "crate::lookup::<i32>",
            false,
        );
        assert_eq!(f["parameters"][0], json!({"mode":"READ","type":"IntArray"}));
        assert_eq!(f["result"], json!({"mode":"COPY","type":"Int?"}));
    }

    #[test]
    #[should_panic(expected = "ambiguous return lifetime")]
    fn refuses_two_possible_owners() {
        project(
            "fn view<'a>(a: &'a Book, b: &'a Book) -> &'a str",
            "crate::view",
            false,
        );
    }

    #[test]
    #[should_panic(expected = "unsupported generic constraints")]
    fn no_implicit_clone() {
        project(
            "fn duplicate<T: Clone>(a: T) -> T",
            "crate::duplicate::<i32>",
            false,
        );
    }

    #[test]
    #[should_panic(expected = "only borrowed")]
    fn does_not_change_public_slice_to_vec() {
        project("fn sum(xs: &[i32]) -> i32", "", true);
    }
}
