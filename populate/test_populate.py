#!/usr/bin/env python3
import gzip
import io
import os
import tarfile
import tempfile
import unittest
from unittest import mock
import zipfile
from pathlib import Path

import populate


class PopulateConvertersTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_convert_go_and_mi_obo(self) -> None:
        obo = self.root / "go-basic.obo"
        obo.write_text(
            """format-version: 1.2

[Term]
id: GO:0003674
name: molecular_function
namespace: molecular_function
def: "A molecular process with \\"quoted\\" text." [GOC:go_curators]

[Term]
id: GO:0004180
name: carboxypeptidase activity
namespace: molecular_function
def: "Catalysis of hydrolysis." [GOC:ai]
is_a: GO:0003674 ! molecular_function
relationship: part_of GO:0003674 ! molecular_function

[Term]
id: GO:0000002
name: obsolete term
namespace: biological_process
is_obsolete: true
""",
            encoding="utf-8",
        )
        nodes_out = self.root / "go_nodes.tsv"
        rels_out = self.root / "go_rels.tsv"
        n_count, r_count = populate.convert_obo(obo, nodes_out, rels_out, "GO", include_term_type=True)

        self.assertEqual(n_count, 2)
        self.assertEqual(r_count, 2)
        node_lines = nodes_out.read_text(encoding="utf-8").splitlines()
        self.assertEqual(node_lines[0], "acc:ID(GO)\tid\tname\tterm_type\tdefinition")
        self.assertIn('""quoted""', node_lines[1])
        rel_lines = rels_out.read_text(encoding="utf-8").splitlines()
        self.assertEqual(rel_lines[0], ":START_ID(GO)\t:END_ID(GO)\t:TYPE")
        self.assertIn("GO:0004180\tGO:0003674\tis_a", rel_lines)
        self.assertIn("GO:0004180\tGO:0003674\tpart_of", rel_lines)

    def test_convert_taxonomy_skips_root_self_loop(self) -> None:
        tar_path = self.root / "taxdump.tar.gz"
        names_data = (
            '1\t|\troot\t|\t\t|\tscientific name\t|\n'
            '9606\t|\tHomo sapiens\t|\t\t|\tscientific name\t|\n'
            '9606\t|\t"human" $alias\t|\t\t|\tgenbank common name\t|\n'
        ).encode("utf-8")
        nodes_data = (
            "1\t|\t1\t|\tno rank\t|\t\n"
            "9606\t|\t1\t|\tspecies\t|\t\n"
        ).encode("utf-8")

        with tarfile.open(tar_path, "w:gz") as tar:
            for name, payload in [("names.dmp", names_data), ("nodes.dmp", nodes_data)]:
                info = tarfile.TarInfo(name=name)
                info.size = len(payload)
                tar.addfile(info, io.BytesIO(payload))

        nodes_out = self.root / "tax_nodes.tsv"
        rels_out = self.root / "tax_rels.tsv"
        n_count, r_count = populate.convert_taxonomy(tar_path, nodes_out, rels_out)

        self.assertEqual(n_count, 2)
        self.assertEqual(r_count, 1)  # root 1->1 self-loop skipped
        rel_lines = rels_out.read_text(encoding="utf-8").splitlines()
        self.assertEqual(rel_lines, [":START_ID(TAXID)\t:END_ID(TAXID)\t:TYPE", "9606\t1\thas_parent"])
        node_lines = nodes_out.read_text(encoding="utf-8").splitlines()
        self.assertIn('""human""', node_lines[2])

    def test_convert_gpi_isoforms_and_gpa(self) -> None:
        gpi_gz = self.root / "sample.gpi.gz"
        with gzip.open(gpi_gz, "wt", encoding="utf-8") as fh:
            fh.write("!gpi-version: 1.2\n")
            fh.write('UniProtKB\tQ96IY4\tCPB2\tCarboxypeptidase "B2"\t\tprotein\ttaxon:9606\t\t\t\n')
            fh.write("UniProtKB\tQ96IY4-2\tCPB2\tIsoform 2\t\tprotein\ttaxon:9606\tUniProtKB:Q96IY4\t\t\n")

        varsplic_gz = self.root / "varsplic.fasta.gz"
        with gzip.open(varsplic_gz, "wt", encoding="utf-8") as fh:
            fh.write(">sp|Q96IY4-2|CPB2_HUMAN Isoform 2\nMKL\n")
            fh.write(">sp|P00734-2|THRB_HUMAN Isoform 2\nMKL\n")

        counts = populate.convert_gpi_and_isoforms(
            gpi_gz,
            varsplic_gz,
            self.root / "mol_gpi.tsv",
            self.root / "mol_iso.tsv",
            self.root / "mol_tax.tsv",
            self.root / "mol_iso_rels.tsv",
        )
        self.assertEqual(counts["mol_gpi_nodes"], 2)
        self.assertEqual(counts["mol_tax_rels"], 2)
        iso_rels = (self.root / "mol_iso_rels.tsv").read_text(encoding="utf-8").splitlines()
        self.assertIn("Q96IY4-2\tQ96IY4\tisoform_of", iso_rels)
        self.assertIn("Q96IY4-1\tQ96IY4\tisoform_of", iso_rels)
        self.assertIn("P00734-1\tP00734\tisoform_of", iso_rels)
        self.assertIn("P00734-2\tP00734\tisoform_of", iso_rels)

        gpa_gz = self.root / "sample.gpa.gz"
        with gzip.open(gpa_gz, "wt", encoding="utf-8") as fh:
            fh.write("gpa-version: 1.1\n!comment\n")
            fh.write("UniProtKB\tQ96IY4\tenables\tGO:0004180\tGO_REF:1\tECO:0000314\t\t\t20261201\tUniProt\n")

        gpa_count = populate.convert_gpa(gpa_gz, self.root / "mol_go.tsv")
        self.assertEqual(gpa_count, 1)
        self.assertIn(
            "Q96IY4\tenables\tGO:0004180\tGO_REF:1\tECO:0000314\thas_go",
            (self.root / "mol_go.tsv").read_text(encoding="utf-8"),
        )

    def test_convert_intact_zip_keeps_isoforms_skips_pro_chains(self) -> None:
        intact_zip = self.root / "intact.zip"
        cols_ok = [""] * 32
        cols_ok[0] = "uniprotkb:Q96IY4-2"
        cols_ok[1] = "uniprotkb:P00734"
        cols_ok[6] = 'psi-mi:"MI:0084"(phage display)'
        cols_ok[11] = 'psi-mi:"MI:0407"(direct interaction)'
        cols_ok[14] = "intact-miscore:0.67"
        cols_ok[31] = "2026/01/15"

        cols_pro = list(cols_ok)
        cols_pro[0] = "uniprotkb:Q96IY4-PRO_0000012345"

        with zipfile.ZipFile(intact_zip, "w") as zf:
            zf.writestr(
                "intact.txt",
                "#header\n" + "\t".join(cols_ok) + "\n" + "\t".join(cols_pro) + "\n",
            )

        out = self.root / "intact_rels.tsv"
        count = populate.convert_intact(intact_zip, out)
        self.assertEqual(count, 1)
        lines = out.read_text(encoding="utf-8").splitlines()
        self.assertEqual(
            lines[1],
            "Q96IY4-2\tP00734\tMI:0084\tMI:0407\t0.67\t2026-01-15\tinteracts_with\tIntAct",
        )

    def test_convert_xrefs_with_source_filter(self) -> None:
        xref_gz = self.root / "idmapping.dat.gz"
        with gzip.open(xref_gz, "wt", encoding="utf-8") as fh:
            fh.write("Q96IY4\tGeneID\t1361\n")
            fh.write("Q96IY4\tPDB\t1KWM\n")
            fh.write("Q96IY4\tUniParc\tUPI0001\n")

        count = populate.convert_xrefs(
            xref_gz,
            self.root / "xref_nodes.tsv",
            self.root / "xref_rels.tsv",
            allowed_sources={"GeneID", "PDB"},
        )
        self.assertEqual(count, 2)
        nodes = (self.root / "xref_nodes.tsv").read_text(encoding="utf-8").splitlines()
        self.assertIn("GeneID:1361\t1361\tGeneID", nodes)
        self.assertIn("PDB:1KWM\t1KWM\tPDB", nodes)

    def test_database_default_and_overrides(self) -> None:
        with mock.patch.dict(os.environ, {}, clear=True):
            args = populate.build_parser().parse_args(["import"])
            self.assertEqual(args.database, "biorelation")

        with mock.patch.dict(os.environ, {"NEO4J_DATABASE": "customdb"}, clear=True):
            args = populate.build_parser().parse_args(["import"])
            self.assertEqual(args.database, "customdb")

            args_cli = populate.build_parser().parse_args(["import", "--database", "clidb"])
            self.assertEqual(args_cli.database, "clidb")


if __name__ == "__main__":
    unittest.main()
