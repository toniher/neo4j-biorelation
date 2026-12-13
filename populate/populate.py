#!/usr/bin/env python3
"""Neo4j 5.26+ biorelation data population CLI (Python 3 stdlib only).

Downloads biological datasets (GO, MI, NCBI Taxonomy, UniProt GOA, splice
isoforms, IntAct, and optional UniProt idmapping XREFs), streams them directly
into Neo4j 5 typed-ID-space TSVs without large uncompressed intermediates, and
runs `neo4j-admin database import full`.
"""

from __future__ import annotations

import argparse
import gzip
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import tarfile
import urllib.request
import zipfile
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterable, Optional, Set, Tuple

GO_OBO_URL = "https://current.geneontology.org/ontology/go-basic.obo"
MI_OBO_URL = "https://purl.obolibrary.org/obo/mi.obo"
TAX_URL = "https://ftp.ncbi.nlm.nih.gov/pub/taxonomy/taxdump.tar.gz"
TAX_MD5_URL = "https://ftp.ncbi.nlm.nih.gov/pub/taxonomy/taxdump.tar.gz.md5"
VARSPLIC_URL = (
    "https://ftp.uniprot.org/pub/databases/uniprot/current_release/"
    "knowledgebase/complete/uniprot_sprot_varsplic.fasta.gz"
)
INTACT_ZIP_URL = "https://ftp.ebi.ac.uk/pub/databases/intact/current/psimitab/intact.zip"

PROFILES = {
    "full": {
        "gpi_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_all.gpi.gz",
        "gpi_md5_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_all.gpi.gz.md5",
        "gpa_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_all.gpa.gz",
        "gpa_md5_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_all.gpa.gz.md5",
        "xref_url": (
            "https://ftp.uniprot.org/pub/databases/uniprot/current_release/"
            "knowledgebase/idmapping/idmapping.dat.gz"
        ),
    },
    "gcrp": {
        "gpi_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_gcrp.gpi.gz",
        "gpi_md5_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_gcrp.gpi.gz.md5",
        "gpa_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_gcrp.gpa.gz",
        "gpa_md5_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/UNIPROT/goa_uniprot_gcrp.gpa.gz.md5",
        "xref_url": (
            "https://ftp.uniprot.org/pub/databases/uniprot/current_release/"
            "knowledgebase/idmapping/idmapping.dat.gz"
        ),
    },
    "human": {
        "gpi_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/HUMAN/goa_human.gpi.gz",
        "gpi_md5_url": None,
        "gpa_url": "https://ftp.ebi.ac.uk/pub/databases/GO/goa/HUMAN/goa_human.gpa.gz",
        "gpa_md5_url": None,
        "xref_url": (
            "https://ftp.uniprot.org/pub/databases/uniprot/current_release/"
            "knowledgebase/idmapping/by_organism/HUMAN_9606_idmapping.dat.gz"
        ),
    },
}

OBO_DEF_RE = re.compile(r'^"((?:\\.|[^"\\])*)"')
FASTA_ACC_RE = re.compile(r"^>\w+\|([^|\s]+)\|")
PSIMI_RE = re.compile(r'psi-mi:"(MI:\d+)"')
MISCORE_RE = re.compile(r"intact-miscore:([^\s|]+)")
DATE_RE = re.compile(r"^\d{4}-\d{2}-\d{2}$")


def log(msg: str) -> None:
    ts = datetime.now(timezone.utc).strftime("%H:%M:%S")
    print(f"[{ts}] {msg}", file=sys.stderr, flush=True)


def escape_tsv(value: str) -> str:
    """Sanitize a field for TAB-delimited neo4j-admin CSV import."""
    cleaned = value.replace("\t", " ").replace("\r", " ").replace("\n", " ")
    if '"' in cleaned:
        cleaned = '"' + cleaned.replace('"', '""') + '"'
    return cleaned


def write_tsv_row(out: io.TextIOBase, fields: Iterable[str]) -> None:
    out.write("\t".join(escape_tsv(f) for f in fields) + "\n")


def md5_file(path: Path) -> str:
    h = hashlib.md5()
    with path.open("rb") as fh:
        for chunk in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def download_file(url: str, dest: Path, force: bool = False, md5_url: Optional[str] = None) -> dict:
    dest.parent.mkdir(parents=True, exist_ok=True)
    last_modified = None

    if dest.exists() and not force:
        log(f"Reusing existing {dest.name}")
    else:
        log(f"Downloading {url} -> {dest}")
        tmp = dest.with_suffix(dest.suffix + ".part")
        req = urllib.request.Request(url, headers={"User-Agent": "neo4j-biorelation-populate/1.0"})
        with urllib.request.urlopen(req) as resp, tmp.open("wb") as out:
            last_modified = resp.headers.get("Last-Modified")
            shutil.copyfileobj(resp, out, length=1024 * 1024)
        tmp.replace(dest)

    expected_md5 = None
    if md5_url:
        try:
            req = urllib.request.Request(md5_url, headers={"User-Agent": "neo4j-biorelation-populate/1.0"})
            with urllib.request.urlopen(req) as resp:
                expected_md5 = resp.read().decode("utf-8", errors="replace").strip().split()[0]
            actual_md5 = md5_file(dest)
            if actual_md5.lower() != expected_md5.lower():
                raise ValueError(f"MD5 mismatch for {dest.name}: expected {expected_md5}, got {actual_md5}")
            log(f"Verified MD5 for {dest.name}")
        except urllib.error.HTTPError as exc:
            log(f"Warning: could not fetch MD5 from {md5_url} ({exc}); continuing")

    return {
        "url": url,
        "file": str(dest),
        "size_bytes": dest.stat().st_size,
        "last_modified": last_modified,
        "md5_verified": expected_md5 is not None,
    }


def _parse_obo_def(raw: str) -> str:
    m = OBO_DEF_RE.match(raw.strip())
    if not m:
        return raw.strip()
    return m.group(1).replace('\\"', '"').replace("\\\\", "\\")


def convert_obo(
    obo_path: Path,
    nodes_out: Path,
    rels_out: Path,
    id_space: str,
    include_term_type: bool = True,
) -> Tuple[int, int]:
    """Convert an OBO 1.2 ontology file (go-basic.obo or mi.obo) into Neo4j 5 import TSVs."""
    nodes_out.parent.mkdir(parents=True, exist_ok=True)
    node_count = 0
    rel_count = 0

    def flush_stanza(
        stanza: Optional[dict],
        n_fh: io.TextIOBase,
        r_fh: io.TextIOBase,
    ) -> None:
        nonlocal node_count, rel_count
        if not stanza or stanza.get("obsolete") or not stanza.get("id"):
            return
        term_id = stanza["id"]
        name = stanza.get("name", "")
        definition = stanza.get("def", "")
        if include_term_type:
            write_tsv_row(n_fh, [term_id, term_id, name, stanza.get("namespace", ""), definition])
        else:
            write_tsv_row(n_fh, [term_id, name, definition])
        node_count += 1

        for rel_type, target_id in stanza.get("rels", []):
            write_tsv_row(r_fh, [term_id, target_id, rel_type])
            rel_count += 1

    with (
        obo_path.open("r", encoding="utf-8", errors="replace") as src,
        nodes_out.open("w", encoding="utf-8") as n_fh,
        rels_out.open("w", encoding="utf-8") as r_fh,
    ):
        if include_term_type:
            n_fh.write(f"acc:ID({id_space})\tid\tname\tterm_type\tdefinition\n")
        else:
            n_fh.write(f"id:ID({id_space})\tname\tdefinition\n")
        r_fh.write(f":START_ID({id_space})\t:END_ID({id_space})\t:TYPE\n")

        in_term = False
        stanza: Optional[dict] = None

        for raw_line in src:
            line = raw_line.strip()
            if not line:
                continue
            if line.startswith("["):
                flush_stanza(stanza, n_fh, r_fh)
                in_term = line == "[Term]"
                stanza = {"rels": []} if in_term else None
                continue
            if not in_term or stanza is None:
                continue

            if line.startswith("id: "):
                stanza["id"] = line[4:].strip()
            elif line.startswith("name: "):
                stanza["name"] = line[6:].strip()
            elif line.startswith("namespace: "):
                stanza["namespace"] = line[11:].strip()
            elif line.startswith("def: "):
                stanza["def"] = _parse_obo_def(line[5:])
            elif line.startswith("is_obsolete: true"):
                stanza["obsolete"] = True
            elif line.startswith("is_a: "):
                target = line[6:].split("!", 1)[0].strip().split()[0]
                stanza["rels"].append(("is_a", target))
            elif line.startswith("relationship: "):
                body = line[14:].split("!", 1)[0].strip()
                parts = body.split()
                if len(parts) >= 2:
                    stanza["rels"].append((parts[0], parts[1]))

        flush_stanza(stanza, n_fh, r_fh)

    return node_count, rel_count


def convert_taxonomy(taxdump_tar_gz: Path, nodes_out: Path, rels_out: Path) -> Tuple[int, int]:
    """Stream names.dmp and nodes.dmp from taxdump.tar.gz into TAXID node/edge TSVs."""
    nodes_out.parent.mkdir(parents=True, exist_ok=True)
    scientific_names: dict[str, str] = {}
    all_names: dict[str, list[str]] = {}

    with tarfile.open(taxdump_tar_gz, "r:gz") as tar:
        names_member = tar.extractfile("names.dmp")
        if names_member is None:
            raise FileNotFoundError("names.dmp not found in taxdump.tar.gz")
        with io.TextIOWrapper(names_member, encoding="utf-8", errors="replace") as fh:
            for line in fh:
                parts = line.split("\t|\t")
                if len(parts) < 4:
                    continue
                taxid = parts[0].strip()
                name = parts[1].strip().replace("$", " ")
                name_class = parts[3].split("\t|", 1)[0].strip()
                all_names.setdefault(taxid, []).append(name)
                if name_class == "scientific name":
                    scientific_names[taxid] = name

        nodes_member = tar.extractfile("nodes.dmp")
        if nodes_member is None:
            raise FileNotFoundError("nodes.dmp not found in taxdump.tar.gz")

        node_count = 0
        rel_count = 0
        with (
            io.TextIOWrapper(nodes_member, encoding="utf-8", errors="replace") as fh,
            nodes_out.open("w", encoding="utf-8") as n_fh,
            rels_out.open("w", encoding="utf-8") as r_fh,
        ):
            n_fh.write(":ID(TAXID)\ttaxid:int\trank\tscientific_name\tname:string[]\n")
            r_fh.write(":START_ID(TAXID)\t:END_ID(TAXID)\t:TYPE\n")

            for line in fh:
                parts = line.split("\t|\t")
                if len(parts) < 3:
                    continue
                taxid = parts[0].strip()
                parent_taxid = parts[1].strip()
                rank = parts[2].strip()
                sci = scientific_names.get(taxid, "")
                joined_names = "$".join(all_names.get(taxid, []))

                write_tsv_row(n_fh, [taxid, taxid, rank, sci, joined_names])
                node_count += 1

                # Skip NCBI root self-loop (1 -> 1)
                if parent_taxid and parent_taxid != taxid:
                    write_tsv_row(r_fh, [taxid, parent_taxid, "has_parent"])
                    rel_count += 1

    return node_count, rel_count


def convert_gpi_and_isoforms(
    gpi_gz: Path,
    varsplic_gz: Optional[Path],
    mol_gpi_out: Path,
    mol_iso_out: Path,
    mol_tax_rels_out: Path,
    mol_iso_rels_out: Path,
) -> dict:
    """Single-pass streaming conversion of GPI 1.2 and UniProt varsplic FASTA."""
    mol_gpi_out.parent.mkdir(parents=True, exist_ok=True)
    gpi_nodes = 0
    tax_rels = 0
    iso_nodes = 0
    iso_rels = 0
    seen_iso_edges: Set[Tuple[str, str]] = set()

    with (
        gzip.open(gpi_gz, "rt", encoding="utf-8", errors="replace") as src,
        mol_gpi_out.open("w", encoding="utf-8") as n_fh,
        mol_tax_rels_out.open("w", encoding="utf-8") as t_fh,
        mol_iso_rels_out.open("w", encoding="utf-8") as ir_fh,
    ):
        n_fh.write("id:ID(MOL)\tname\ttype\n")
        t_fh.write(":START_ID(MOL)\t:END_ID(TAXID)\t:TYPE\n")
        ir_fh.write(":START_ID(MOL)\t:END_ID(MOL)\t:TYPE\n")

        for line in src:
            if not line or line.startswith("!"):
                continue
            cols = line.rstrip("\r\n").split("\t")
            if len(cols) < 7:
                continue
            mol_id = cols[1].strip()
            if not mol_id:
                continue
            mol_name = cols[3].strip()
            mol_type = cols[5].strip() or "protein"
            write_tsv_row(n_fh, [mol_id, mol_name, mol_type])
            gpi_nodes += 1

            taxon_field = cols[6].strip()
            if taxon_field.startswith("taxon:"):
                tax_id = taxon_field.split("|", 1)[0].replace("taxon:", "", 1).strip()
                if tax_id.isdigit():
                    write_tsv_row(t_fh, [mol_id, tax_id, "has_taxon"])
                    tax_rels += 1

            if len(cols) >= 8 and cols[7].strip():
                parent_raw = cols[7].strip()
                parent_id = parent_raw.split(":", 1)[-1].strip()
                if parent_id and parent_id != mol_id and (mol_id, parent_id) not in seen_iso_edges:
                    seen_iso_edges.add((mol_id, parent_id))
                    write_tsv_row(ir_fh, [mol_id, parent_id, "isoform_of"])
                    iso_rels += 1

        if varsplic_gz and varsplic_gz.exists():
            isoforms_by_parent: dict[str, Set[str]] = {}
            with gzip.open(varsplic_gz, "rt", encoding="utf-8", errors="replace") as v_src:
                for line in v_src:
                    if not line.startswith(">"):
                        continue
                    m = FASTA_ACC_RE.match(line)
                    if not m:
                        continue
                    iso_id = m.group(1)
                    if "-" not in iso_id:
                        continue
                    parent_id = iso_id.split("-", 1)[0]
                    isoforms_by_parent.setdefault(parent_id, set()).add(iso_id)

            with mol_iso_out.open("w", encoding="utf-8") as iso_n_fh:
                iso_n_fh.write("id:ID(MOL)\ttype\n")
                for parent_id, iso_set in isoforms_by_parent.items():
                    iso_set.add(f"{parent_id}-1")
                    for iso_id in sorted(iso_set):
                        write_tsv_row(iso_n_fh, [iso_id, "protein"])
                        iso_nodes += 1
                        if (iso_id, parent_id) not in seen_iso_edges:
                            seen_iso_edges.add((iso_id, parent_id))
                            write_tsv_row(ir_fh, [iso_id, parent_id, "isoform_of"])
                            iso_rels += 1
        else:
            with mol_iso_out.open("w", encoding="utf-8") as iso_n_fh:
                iso_n_fh.write("id:ID(MOL)\ttype\n")

    return {
        "mol_gpi_nodes": gpi_nodes,
        "mol_iso_nodes": iso_nodes,
        "mol_tax_rels": tax_rels,
        "mol_iso_rels": iso_rels,
    }


def convert_gpa(gpa_gz: Path, mol_go_rels_out: Path) -> int:
    """Stream GOA GPA 1.1 directly into MOL->GO has_go relationship TSV."""
    mol_go_rels_out.parent.mkdir(parents=True, exist_ok=True)
    rel_count = 0
    with (
        gzip.open(gpa_gz, "rt", encoding="utf-8", errors="replace") as src,
        mol_go_rels_out.open("w", encoding="utf-8") as out,
    ):
        out.write(":START_ID(MOL)\tqualifier\t:END_ID(GO)\tref\tevidence\t:TYPE\n")
        for line in src:
            if not line or line.startswith("!") or line.startswith("gpa-"):
                continue
            cols = line.rstrip("\r\n").split("\t")
            if len(cols) < 6:
                continue
            mol_id = cols[1].strip()
            qualifier = cols[2].strip()
            go_acc = cols[3].strip()
            ref = cols[4].strip()
            evidence = cols[5].strip()
            if mol_id and go_acc.startswith("GO:"):
                write_tsv_row(out, [mol_id, qualifier, go_acc, ref, evidence, "has_go"])
                rel_count += 1
    return rel_count


def convert_intact(intact_zip: Path, intact_rels_out: Path) -> int:
    """Stream intact.txt inside intact.zip into MOL->MOL interacts_with TSV."""
    intact_rels_out.parent.mkdir(parents=True, exist_ok=True)
    rel_count = 0

    with zipfile.ZipFile(intact_zip, "r") as zf:
        member_name = next((n for n in zf.namelist() if n.endswith("intact.txt")), None)
        if member_name is None:
            raise FileNotFoundError(f"intact.txt not found inside {intact_zip}")

        with (
            zf.open(member_name, "r") as raw_fh,
            io.TextIOWrapper(raw_fh, encoding="utf-8", errors="replace") as src,
            intact_rels_out.open("w", encoding="utf-8") as out,
        ):
            out.write(
                ":START_ID(MOL)\t:END_ID(MOL)\tmethod\tintype\tconfidence\tupdate:date\t:TYPE\tsource\n"
            )
            for line in src:
                if not line or line.startswith("#"):
                    continue
                cols = line.rstrip("\r\n").split("\t")
                if len(cols) < 32:
                    continue
                a_raw = cols[0].strip()
                b_raw = cols[1].strip()
                if not (a_raw.startswith("uniprotkb:") and b_raw.startswith("uniprotkb:")):
                    continue
                amol = a_raw[len("uniprotkb:") :]
                bmol = b_raw[len("uniprotkb:") :]
                if not amol or not bmol or "-PRO_" in amol or "-PRO_" in bmol:
                    continue

                update = cols[31].strip().replace("/", "-")
                if not DATE_RE.match(update):
                    continue

                m_method = PSIMI_RE.search(cols[6])
                m_intype = PSIMI_RE.search(cols[11])
                m_conf = MISCORE_RE.search(cols[14])

                write_tsv_row(
                    out,
                    [
                        amol,
                        bmol,
                        m_method.group(1) if m_method else "",
                        m_intype.group(1) if m_intype else "",
                        m_conf.group(1) if m_conf else "",
                        update,
                        "interacts_with",
                        "IntAct",
                    ],
                )
                rel_count += 1
    return rel_count


def convert_xrefs(
    idmapping_gz: Path,
    xref_nodes_out: Path,
    xref_rels_out: Path,
    allowed_sources: Optional[Set[str]] = None,
) -> int:
    """Stream UniProt idmapping.dat.gz into XREF node and has_xref relationship TSVs."""
    xref_nodes_out.parent.mkdir(parents=True, exist_ok=True)
    rel_count = 0
    with (
        gzip.open(idmapping_gz, "rt", encoding="utf-8", errors="replace") as src,
        xref_nodes_out.open("w", encoding="utf-8") as n_fh,
        xref_rels_out.open("w", encoding="utf-8") as r_fh,
    ):
        n_fh.write(":ID(XREF)\tid\tsource\n")
        r_fh.write(":START_ID(MOL)\t:END_ID(XREF)\t:TYPE\n")
        for line in src:
            cols = line.rstrip("\r\n").split("\t")
            if len(cols) < 3:
                continue
            mol_id, source, xref_id = cols[0].strip(), cols[1].strip(), cols[2].strip()
            if not mol_id or not source or not xref_id:
                continue
            if allowed_sources and source not in allowed_sources:
                continue
            composite_id = f"{source}:{xref_id}"
            write_tsv_row(n_fh, [composite_id, xref_id, source])
            write_tsv_row(r_fh, [mol_id, composite_id, "has_xref"])
            rel_count += 1
    return rel_count


def stage_download(args: argparse.Namespace) -> dict:
    raw_dir = Path(args.scratch) / "raw"
    profile = PROFILES[args.profile]
    manifest = {
        "profile": args.profile,
        "timestamp_utc": datetime.now(timezone.utc).isoformat(),
        "files": {},
    }

    manifest["files"]["go_obo"] = download_file(GO_OBO_URL, raw_dir / "go-basic.obo", args.force_download)
    manifest["files"]["mi_obo"] = download_file(MI_OBO_URL, raw_dir / "mi.obo", args.force_download)
    manifest["files"]["taxdump"] = download_file(
        TAX_URL, raw_dir / "taxdump.tar.gz", args.force_download, md5_url=TAX_MD5_URL
    )
    manifest["files"]["gpi"] = download_file(
        profile["gpi_url"],
        raw_dir / Path(profile["gpi_url"]).name,
        args.force_download,
        md5_url=profile["gpi_md5_url"],
    )
    manifest["files"]["gpa"] = download_file(
        profile["gpa_url"],
        raw_dir / Path(profile["gpa_url"]).name,
        args.force_download,
        md5_url=profile["gpa_md5_url"],
    )
    manifest["files"]["varsplic"] = download_file(
        VARSPLIC_URL, raw_dir / "uniprot_sprot_varsplic.fasta.gz", args.force_download
    )
    if not args.skip_intact:
        manifest["files"]["intact"] = download_file(INTACT_ZIP_URL, raw_dir / "intact.zip", args.force_download)
    if args.include_xrefs:
        xref_url = profile["xref_url"]
        manifest["files"]["xref"] = download_file(
            xref_url, raw_dir / Path(xref_url).name, args.force_download
        )

    manifest_path = Path(args.scratch) / "manifest.json"
    manifest_path.parent.mkdir(parents=True, exist_ok=True)
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    log(f"Wrote provenance manifest to {manifest_path}")
    return manifest


def stage_prepare(args: argparse.Namespace) -> dict:
    raw_dir = Path(args.scratch) / "raw"
    csv_dir = Path(args.scratch) / "csv"
    csv_dir.mkdir(parents=True, exist_ok=True)
    profile = PROFILES[args.profile]
    counts: dict = {}

    log("Preparing GO from go-basic.obo ...")
    go_n, go_r = convert_obo(
        raw_dir / "go-basic.obo", csv_dir / "go_nodes.tsv", csv_dir / "go_rels.tsv", "GO", True
    )
    counts["go"] = {"nodes": go_n, "rels": go_r}

    log("Preparing MI ontology from mi.obo ...")
    mi_n, mi_r = convert_obo(
        raw_dir / "mi.obo", csv_dir / "mi_nodes.tsv", csv_dir / "mi_rels.tsv", "MI", False
    )
    counts["mi"] = {"nodes": mi_n, "rels": mi_r}

    log("Preparing NCBI Taxonomy from taxdump.tar.gz ...")
    tax_n, tax_r = convert_taxonomy(
        raw_dir / "taxdump.tar.gz", csv_dir / "tax_nodes.tsv", csv_dir / "tax_rels.tsv"
    )
    counts["taxonomy"] = {"nodes": tax_n, "rels": tax_r}

    gpi_file = raw_dir / Path(profile["gpi_url"]).name
    gpa_file = raw_dir / Path(profile["gpa_url"]).name
    varsplic_file = raw_dir / "uniprot_sprot_varsplic.fasta.gz"

    log(f"Preparing MOL entities and isoforms from {gpi_file.name} ...")
    counts["mol"] = convert_gpi_and_isoforms(
        gpi_file,
        varsplic_file if varsplic_file.exists() else None,
        csv_dir / "mol_gpi_nodes.tsv",
        csv_dir / "mol_isoform_nodes.tsv",
        csv_dir / "mol_taxon_rels.tsv",
        csv_dir / "mol_isoform_rels.tsv",
    )

    log(f"Preparing GOA has_go relationships from {gpa_file.name} ...")
    counts["has_go_rels"] = convert_gpa(gpa_file, csv_dir / "mol_go_rels.tsv")

    intact_file = raw_dir / "intact.zip"
    if not args.skip_intact and intact_file.exists():
        log("Preparing IntAct interacts_with relationships from intact.zip ...")
        counts["intact_rels"] = convert_intact(intact_file, csv_dir / "intact_rels.tsv")
    else:
        log("Skipping IntAct preparation")

    xref_file = raw_dir / Path(profile["xref_url"]).name
    if args.include_xrefs and xref_file.exists():
        allowed = (
            {s.strip() for s in args.xref_sources.split(",") if s.strip()}
            if args.xref_sources
            else None
        )
        log(f"Preparing XREF mappings from {xref_file.name} ...")
        counts["xref_rels"] = convert_xrefs(
            xref_file, csv_dir / "xref_nodes.tsv", csv_dir / "xref_rels.tsv", allowed
        )

    log(f"Preparation counts: {json.dumps(counts)}")
    return counts


def stage_import(args: argparse.Namespace) -> None:
    csv_dir = Path(args.scratch) / "csv"
    neo4j_admin = str(Path(args.neo4j_home) / "bin" / "neo4j-admin")

    cmd = [
        neo4j_admin,
        "database",
        "import",
        "full",
        args.database,
        "--overwrite-destination=true",
        "--skip-bad-relationships=true",
        "--skip-duplicate-nodes=true",
        "--array-delimiter=$",
        "--delimiter=TAB",
        "--id-type=STRING",
        f"--nodes=GO={csv_dir / 'go_nodes.tsv'}",
        f"--nodes=MI={csv_dir / 'mi_nodes.tsv'}",
        f"--nodes=TAXID={csv_dir / 'tax_nodes.tsv'}",
        f"--nodes=MOL={csv_dir / 'mol_gpi_nodes.tsv'}",
        f"--nodes=MOL={csv_dir / 'mol_isoform_nodes.tsv'}",
        f"--relationships={csv_dir / 'go_rels.tsv'}",
        f"--relationships={csv_dir / 'mi_rels.tsv'}",
        f"--relationships={csv_dir / 'tax_rels.tsv'}",
        f"--relationships={csv_dir / 'mol_taxon_rels.tsv'}",
        f"--relationships={csv_dir / 'mol_go_rels.tsv'}",
        f"--relationships={csv_dir / 'mol_isoform_rels.tsv'}",
    ]

    intact_csv = csv_dir / "intact_rels.tsv"
    if not args.skip_intact and intact_csv.exists():
        cmd.append(f"--relationships={intact_csv}")

    xref_nodes = csv_dir / "xref_nodes.tsv"
    xref_rels = csv_dir / "xref_rels.tsv"
    if args.include_xrefs and xref_nodes.exists() and xref_rels.exists():
        cmd.append(f"--nodes=XREF={xref_nodes}")
        cmd.append(f"--relationships={xref_rels}")

    log("Running: " + " ".join(cmd))
    subprocess.run(cmd, check=True)


def stage_index(args: argparse.Namespace) -> None:
    cypher_shell = str(Path(args.neo4j_home) / "bin" / "cypher-shell")
    indexes_file = Path(args.indexes_file)
    cmd = [cypher_shell, "-a", args.bolt_uri, "-d", args.database, "-f", str(indexes_file)]
    log("Applying indexes: " + " ".join(cmd))
    subprocess.run(cmd, check=True)


def stage_xref_online(args: argparse.Namespace) -> None:
    """Load an incremental 3-column TSV (id<TAB>source<TAB>xref) via native Neo4j 5 IN TRANSACTIONS."""
    cypher_shell = str(Path(args.neo4j_home) / "bin" / "cypher-shell")
    file_uri = args.tsv_uri
    cypher = f"""
CREATE INDEX xref_id IF NOT EXISTS FOR (n:XREF) ON (n.id);
CREATE INDEX xref_source IF NOT EXISTS FOR (n:XREF) ON (n.source);
LOAD CSV FROM '{file_uri}' AS row FIELDTERMINATOR '\\t'
CALL {{
    WITH row
    WITH trim(row[0]) AS molId, trim(row[1]) AS src, trim(row[2]) AS xrefId
    WHERE molId IS NOT NULL AND molId <> '' AND xrefId IS NOT NULL AND xrefId <> ''
    MATCH (m:MOL {{id: molId}})
    MERGE (x:XREF {{id: xrefId, source: src}})
    MERGE (m)-[:has_xref]->(x)
}} IN TRANSACTIONS OF {args.batch_size} ROWS;
"""
    cmd = [cypher_shell, "-a", args.bolt_uri, "-d", args.database]
    log(f"Running native Neo4j 5 online XREF import from {file_uri} ...")
    subprocess.run(cmd, input=cypher, text=True, check=True)


def build_parser() -> argparse.ArgumentParser:
    default_indexes = str(Path(__file__).resolve().parent / "indexes.cypher")
    parser = argparse.ArgumentParser(
        description="Neo4j 5.26+ biorelation data population pipeline (stdlib-only)."
    )
    parser.add_argument(
        "command",
        choices=["download", "prepare", "import", "index", "xref-online", "all"],
        help="Pipeline stage to run ('all' runs download -> prepare -> import offline).",
    )
    parser.add_argument("--scratch", default=os.environ.get("SCRATCH_DIR", "/scratch"))
    parser.add_argument(
        "--profile",
        choices=sorted(PROFILES.keys()),
        default=os.environ.get("DATASET_PROFILE", "full"),
        help="Dataset size profile: full (UniProtKB), gcrp (reference proteomes), or human (fast smoke test).",
    )
    parser.add_argument("--neo4j-home", default=os.environ.get("NEO4J_HOME", "/var/lib/neo4j"))
    parser.add_argument("--database", default=os.environ.get("NEO4J_DATABASE", "biorelation"))
    parser.add_argument("--bolt-uri", default=os.environ.get("NEO4J_BOLT_URI", "bolt://localhost:7687"))
    parser.add_argument("--indexes-file", default=default_indexes)
    parser.add_argument("--force-download", action="store_true", help="Re-download existing archives.")
    parser.add_argument("--skip-intact", action="store_true", help="Skip IntAct download/import.")
    parser.add_argument("--include-xrefs", action="store_true", help="Include UniProt idmapping XREFs.")
    parser.add_argument(
        "--xref-sources",
        default=os.environ.get("XREF_SOURCES", ""),
        help="Optional comma-separated UniProt idmapping source allowlist (e.g. GeneID,Ensembl,PDB).",
    )
    parser.add_argument(
        "--tsv-uri",
        default="",
        help="For xref-online: file:/// URI under Neo4j's import directory.",
    )
    parser.add_argument("--batch-size", type=int, default=10000, help="Batch size for xref-online.")
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)

    if args.command == "download":
        stage_download(args)
    elif args.command == "prepare":
        stage_prepare(args)
    elif args.command == "import":
        stage_import(args)
    elif args.command == "index":
        stage_index(args)
    elif args.command == "xref-online":
        if not args.tsv_uri:
            parser.error("--tsv-uri is required for xref-online (e.g. file:///idmapping.tsv)")
        stage_xref_online(args)
    elif args.command == "all":
        stage_download(args)
        stage_prepare(args)
        stage_import(args)

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
