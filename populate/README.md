# Data population pipeline (`populate/`)

`populate.py` downloads and streams biomedical source archives into Neo4j 5 typed-ID-space TSVs, then runs `neo4j-admin database import full`.

Sources included by default:
- Gene Ontology (`go-basic.obo`)
- Molecular Interaction CV (`mi.obo`)
- NCBI Taxonomy (`taxdump.tar.gz`)
- UniProt GOA annotations (`goa_*.gpi.gz`, `goa_*.gpa.gz`)
- UniProt Swiss-Prot splice isoforms (`uniprot_sprot_varsplic.fasta.gz`)
- IntAct molecular interactions (`intact.zip`, skippable with `--skip-intact`)
- UniProt ID mapping (`idmapping*.dat.gz`, opt-in with `--include-xrefs`)

The pipeline targets Neo4j 5.x (5.26.34 LTS), uses only the Python 3 standard library (no `pip` dependencies), and does not require APOC. Archives (`.gz`, `.tar.gz`, `.zip`) are streamed directly rather than decompressed to disk.

## Files

- `populate.py`: CLI implementing `download`, `prepare`, `import`, `index`, `xref-online`, and `all` (`download` -> `prepare` -> `import`).
- `indexes.cypher`: Neo4j 5 constraints, range indexes, and fulltext indexes, applied once after starting Neo4j.
- `test_populate.py`: `unittest` suite covering the streaming converters.

## Dataset profiles (`--profile`)

| Profile | GOA source | Use case |
|---|---|---|
| `full` (default) | `goa_uniprot_all.{gpi,gpa}.gz` | Full UniProtKB graph |
| `gcrp` | `goa_uniprot_gcrp.{gpi,gpa}.gz` | Gene-Centric Reference Proteomes |
| `human` | `goa_human.{gpi,gpa}.gz` (~10 MB) | Fast local smoke test or CI (pair with `--skip-intact`) |

## Quickstart with Docker Compose

From the repository root:

```bash
# 1. Build image (Neo4j 5.26.34 + /biodb plugin + populate/)
docker compose build

# 2. Offline bulk import while Neo4j is stopped
DATASET_PROFILE=human docker compose --profile populate run --rm populate all --skip-intact
# Full UniProtKB + IntAct load:
# DATASET_PROFILE=full docker compose --profile populate run --rm populate all

# 3. Start Neo4j
docker compose up -d neo4j

# 4. Create constraints and indexes once
docker compose exec neo4j cypher-shell -f /opt/biorelation/populate/indexes.cypher
```

## CLI options

Run `python3 populate/populate.py <command> [options]` where `<command>` is one of `download`, `prepare`, `import`, `index`, `xref-online`, or `all`.

Common options (environment-variable defaults in parentheses):
- `--scratch PATH` (`SCRATCH_DIR`, default `/scratch`): directory for downloaded archives (`raw/`), generated TSVs (`csv/`), and `manifest.json`.
- `--profile {full,gcrp,human}` (`DATASET_PROFILE`, default `full`): GOA and idmapping dataset size.
- `--neo4j-home PATH` (`NEO4J_HOME`, default `/var/lib/neo4j`): Neo4j installation path for `neo4j-admin` and `cypher-shell`.
- `--database NAME` (`NEO4J_DATABASE`, default `biorelation`): target database name.
- `--force-download`: re-download archives already present in `<scratch>/raw/`.
- `--skip-intact`: skip IntAct download, parsing, and import.
- `--include-xrefs`: include UniProt idmapping `XREF` nodes and `has_xref` edges during offline import.
- `--xref-sources LIST` (`XREF_SOURCES`): comma-separated source allowlist (for example `GeneID,Ensembl,PDB`).

`download` reuses existing files in `<scratch>/raw/` unless `--force-download` is set, verifies upstream `.md5` checksums where published, and writes `<scratch>/manifest.json` with source URLs, byte sizes, and timestamps.

## Optional UniProt XREF mappings

Offline bulk mode (fastest; deduplicated off-heap by `neo4j-admin` with `--skip-duplicate-nodes=true`):

```bash
DATASET_PROFILE=human docker compose --profile populate run --rm populate all \
    --include-xrefs --xref-sources GeneID,Ensembl,PDB
```

Online incremental mode against a running Neo4j server using native `LOAD CSV ... CALL { ... } IN TRANSACTIONS` (expects a 3-column tab-separated file `mol_id<TAB>source<TAB>xref_id` under Neo4j's import directory):

```bash
docker compose exec neo4j python3 /opt/biorelation/populate/populate.py xref-online \
    --tsv-uri file:///my_xrefs.tsv --batch-size 10000
```

## Graph schema

Node labels:
- `GO`: `acc` (`:ID(GO)`, e.g. `GO:0008150`), `id` (same value as `acc`), `name`, `term_type`, `definition`
- `MI`: `id` (`:ID(MI)`, e.g. `MI:0084`), `name`, `definition`
- `TAXID`: `taxid:int` (`:ID(TAXID)`, e.g. `9606`), `rank`, `scientific_name`, `name:string[]`
- `MOL`: `id` (`:ID(MOL)`, UniProt accession or isoform `ACC-n`), `name`, `type`
- `XREF` (optional): `id`, `source` (`:ID(XREF)` = `<source>:<id>`)

Relationships:
- GO hierarchy: `is_a`, `part_of`, `regulates`, `positively_regulates`, `negatively_regulates` (`GO` -> `GO`, child to parent)
- MI hierarchy: `is_a`, `part_of`, and other OBO relation types (`MI` -> `MI`)
- `has_parent` (`TAXID` -> `TAXID`; root `1 -> 1` self-loop excluded)
- `has_taxon` (`MOL` -> `TAXID`)
- `has_go` (`MOL` -> `GO`; properties `qualifier`, `ref`, `evidence`)
- `isoform_of` (`MOL` -> `MOL`)
- `interacts_with` (`MOL` -> `MOL`, from IntAct; properties `method`, `intype`, `confidence`, `update:date`, `source`)
- `has_xref` (optional, `MOL` -> `XREF`)

## Tests

```bash
python3 -m unittest discover -s populate -p 'test_*.py' -v
```
