# Data population pipeline (`populate/`)

Streams biomedical source datasets — **Gene Ontology (`go-basic.obo`)**, **Molecular Interaction CV (`mi.obo`)**, **NCBI Taxonomy**, **UniProt GOA (`.gpi.gz` / `.gpa.gz`)**, **UniProt splice isoforms (`varsplic`)**, **IntAct (`intact.zip`)**, and optional **UniProt idmapping (`XREF`)** — directly into Neo4j 5 typed-ID-space TSVs and runs `neo4j-admin database import full`.

- Targets **Neo4j 5.x (5.26.34 LTS)**.
- **Zero `pip` dependencies** (Python 3 standard library only) and **no APOC required**.
- Streams `.gz`, `.tar.gz`, and `.zip` archives directly without extracting 100+ GB of uncompressed intermediate files.

## Files

- **`populate.py`** — CLI with stages `download`, `prepare`, `import`, `index`, `xref-online`, and `all` (`download` → `prepare` → `import`).
- **`indexes.cypher`** — Declarative Neo4j 5 constraints, range indexes, and fulltext indexes (run once after starting Neo4j).
- **`test_populate.py`** — Python `unittest` suite for all streaming converters.

## Dataset profiles (`--profile`)

| Profile | GOA source | Size / Use case |
|---|---|---|
| `full` *(default)* | `goa_uniprot_all.{gpi,gpa}.gz` | Full UniProtKB production graph |
| `gcrp` | `goa_uniprot_gcrp.{gpi,gpa}.gz` | Gene-Centric Reference Proteomes |
| `human` | `goa_human.{gpi,gpa}.gz` (~10 MB) | Fast local smoke test / CI (combine with `--skip-intact` for <2 min runs) |

## Quickstart with Docker Compose

From the repository root:

```bash
# 1. Build image (Neo4j 5.26.34 + shaded /biodb plugin + populate/)
docker compose build

# 2. Offline bulk import (while Neo4j is stopped)
DATASET_PROFILE=human docker compose --profile populate run --rm populate --skip-intact
# Production full load:
# DATASET_PROFILE=full docker compose --profile populate run --rm populate

# 3. Start Neo4j server
docker compose up -d neo4j

# 4. Create indexes/constraints once
docker compose exec neo4j cypher-shell -f /opt/biorelation/populate/indexes.cypher
```

## Optional UniProt XREF mappings

- **Offline bulk mode** (fastest, deduplicated off-heap via `--skip-duplicate-nodes=true`):
  ```bash
  DATASET_PROFILE=human docker compose --profile populate run --rm populate \
      --include-xrefs --xref-sources GeneID,Ensembl,PDB
  ```
- **Online incremental mode** (native Neo4j 5 `LOAD CSV ... CALL { ... } IN TRANSACTIONS`, no APOC needed):
  ```bash
  docker compose exec neo4j python3 /opt/biorelation/populate/populate.py xref-online \
      --tsv-uri file:///my_xrefs.tsv
  ```

## Provenance & re-downloads

- `download` reuses existing archives in `<scratch>/raw/` unless `--force-download` is passed, verifies upstream `.md5` checksums where published, and writes `<scratch>/manifest.json` with URLs, sizes, and timestamps.

## Graph schema produced

- **Node labels**
  - `GO` — `acc` (`:ID(GO)`, e.g. `GO:0008150`), `id` (aliased to `acc`), `name`, `term_type`, `definition`
  - `MI` — `id` (`:ID(MI)`, e.g. `MI:0084`), `name`, `definition`
  - `TAXID` — `taxid:int` (`:ID(TAXID)`, e.g. `9606`), `rank`, `scientific_name`, `name:string[]`
  - `MOL` — `id` (`:ID(MOL)`, UniProt accession or `ACC-n`), `name`, `type`
  - `XREF` *(optional)* — `id`, `source` (`:ID(XREF)` = `<source>:<id>`)
- **Relationships**
  - GO hierarchy: `is_a`, `part_of`, `regulates`, `positively_regulates`, `negatively_regulates` (`GO`→`GO`, child→parent)
  - MI hierarchy: `is_a`, `part_of`, … (`MI`→`MI`)
  - `has_parent` (`TAXID`→`TAXID`, root `1→1` self-loop excluded)
  - `has_taxon` (`MOL`→`TAXID`)
  - `has_go` (`MOL`→`GO`; props `qualifier`, `ref`, `evidence`)
  - `isoform_of` (`MOL`→`MOL`)
  - `interacts_with` (`MOL`→`MOL`, from IntAct; props `method`, `intype`, `confidence`, `update:date`, `source`)
  - `has_xref` *(optional)* (`MOL`→`XREF`)

## Tests

```bash
python3 -m unittest discover -s populate -p 'test_*.py' -v
```
