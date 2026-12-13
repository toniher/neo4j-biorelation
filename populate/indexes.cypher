// Neo4j 5.26+ biorelation schema indexes and constraints.
// Apply once after offline `neo4j-admin database import full` with the Neo4j server running:
//   cypher-shell -d biorelation -f /opt/biorelation/populate/indexes.cypher

// GO
CREATE CONSTRAINT go_acc_unique IF NOT EXISTS FOR (n:GO) REQUIRE n.acc IS UNIQUE;
CREATE INDEX go_id IF NOT EXISTS FOR (n:GO) ON (n.id);
CREATE INDEX go_term_type IF NOT EXISTS FOR (n:GO) ON (n.term_type);

// MI (Molecular Interaction controlled vocabulary)
CREATE CONSTRAINT mi_id_unique IF NOT EXISTS FOR (n:MI) REQUIRE n.id IS UNIQUE;

// TAXID
CREATE CONSTRAINT tax_taxid_unique IF NOT EXISTS FOR (n:TAXID) REQUIRE n.taxid IS UNIQUE;
CREATE INDEX tax_rank IF NOT EXISTS FOR (n:TAXID) ON (n.rank);
CREATE INDEX tax_scientific_name IF NOT EXISTS FOR (n:TAXID) ON (n.scientific_name);

// MOL
CREATE CONSTRAINT mol_id_unique IF NOT EXISTS FOR (n:MOL) REQUIRE n.id IS UNIQUE;
CREATE INDEX mol_name IF NOT EXISTS FOR (n:MOL) ON (n.name);
CREATE INDEX mol_type IF NOT EXISTS FOR (n:MOL) ON (n.type);

// XREF (optional)
CREATE INDEX xref_id IF NOT EXISTS FOR (n:XREF) ON (n.id);
CREATE INDEX xref_source IF NOT EXISTS FOR (n:XREF) ON (n.source);

// has_go relationship indexes
CREATE INDEX has_go_evidence IF NOT EXISTS FOR ()-[r:has_go]-() ON (r.evidence);
CREATE INDEX has_go_ref IF NOT EXISTS FOR ()-[r:has_go]-() ON (r.ref);
CREATE INDEX has_go_qualifier IF NOT EXISTS FOR ()-[r:has_go]-() ON (r.qualifier);

CREATE FULLTEXT INDEX go_evidence IF NOT EXISTS FOR ()-[r:has_go]-() ON EACH [r.evidence];
CREATE FULLTEXT INDEX go_ref IF NOT EXISTS FOR ()-[r:has_go]-() ON EACH [r.ref];
CREATE FULLTEXT INDEX go_qualifier IF NOT EXISTS FOR ()-[r:has_go]-() ON EACH [r.qualifier];

// interacts_with relationship indexes
CREATE INDEX interacts_method IF NOT EXISTS FOR ()-[r:interacts_with]-() ON (r.method);
CREATE INDEX interacts_intype IF NOT EXISTS FOR ()-[r:interacts_with]-() ON (r.intype);
CREATE INDEX interacts_confidence IF NOT EXISTS FOR ()-[r:interacts_with]-() ON (r.confidence);
CREATE INDEX interacts_update IF NOT EXISTS FOR ()-[r:interacts_with]-() ON (r.update);
CREATE INDEX interacts_source IF NOT EXISTS FOR ()-[r:interacts_with]-() ON (r.source);

CREATE FULLTEXT INDEX interact_method IF NOT EXISTS FOR ()-[r:interacts_with]-() ON EACH [r.method];
CREATE FULLTEXT INDEX interact_type IF NOT EXISTS FOR ()-[r:interacts_with]-() ON EACH [r.intype];
CREATE FULLTEXT INDEX interact_source IF NOT EXISTS FOR ()-[r:interacts_with]-() ON EACH [r.source];

// Wait until all indexes are ONLINE
CALL db.awaitIndexes(3600);
