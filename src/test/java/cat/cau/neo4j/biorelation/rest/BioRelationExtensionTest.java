package cat.cau.neo4j.biorelation.rest;

import com.eclipsesource.json.Json;
import com.eclipsesource.json.JsonArray;
import com.eclipsesource.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.harness.Neo4j;
import org.neo4j.harness.Neo4jBuilders;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BioRelationExtensionTest {

    private static Neo4j embeddedDatabaseServer;
    private static HttpClient httpClient;

    private static final String FIXTURE = """
            CREATE (goMF:GO {acc: 'GO:0003674', id: 'GO:0003674', term_type: 'molecular_function', name: 'molecular_function', definition: 'Root MF'})
            CREATE (goPep:GO {acc: 'GO:0008233', id: 'GO:0008233', term_type: 'molecular_function', name: 'peptidase activity', definition: 'Catalysis of hydrolysis of peptide bonds'})
            CREATE (goCarb:GO {acc: 'GO:0004180', id: 'GO:0004180', term_type: 'molecular_function', name: 'carboxypeptidase activity', definition: 'Carboxypeptidase'})
            CREATE (goEndo:GO {acc: 'GO:0004866', id: 'GO:0004866', term_type: 'molecular_function', name: 'endopeptidase inhibitor', definition: 'Endopeptidase'})
            CREATE (goBP:GO {acc: 'GO:0008150', id: 'GO:0008150', term_type: 'biological_process', name: 'biological_process', definition: 'Root BP'})
            CREATE (goProt:GO {acc: 'GO:0006508', id: 'GO:0006508', term_type: 'biological_process', name: 'proteolysis', definition: 'Hydrolysis of proteins'})
            CREATE (goPep)-[:is_a]->(goMF)
            CREATE (goCarb)-[:is_a]->(goPep)
            CREATE (goEndo)-[:part_of]->(goPep)
            CREATE (goProt)-[:is_a]->(goBP)

            CREATE (tRoot:TAXID {taxid: 1, rank: 'no rank', scientific_name: 'root', name: ['root']})
            CREATE (tMam:TAXID {taxid: 40674, rank: 'class', scientific_name: 'Mammalia', name: ['Mammalia', 'mammals']})
            CREATE (tHum:TAXID {taxid: 9606, rank: 'species', scientific_name: 'Homo sapiens', name: ['Homo sapiens', 'human']})
            CREATE (tRat:TAXID {taxid: 10114, rank: 'species', scientific_name: 'Rattus norvegicus', name: ['Rattus norvegicus', 'rat']})
            CREATE (tMam)-[:has_parent]->(tRoot)
            CREATE (tHum)-[:has_parent]->(tMam)
            CREATE (tRat)-[:has_parent]->(tMam)

            CREATE (m1:MOL {id: 'Q96IY4', name: 'Carboxypeptidase B2', type: 'protein'})
            CREATE (m2:MOL {id: 'P00734', name: 'Prothrombin', type: 'protein'})
            CREATE (m3:MOL {id: 'P00999', name: 'Rat peptidase', type: 'protein'})
            CREATE (m1)-[:has_go {qualifier: 'enables', ref: 'GO_REF:1', evidence: 'ECO:0000314'}]->(goCarb)
            CREATE (m1)-[:has_go {qualifier: 'involved_in', ref: 'GO_REF:1', evidence: 'ECO:0000314'}]->(goProt)
            CREATE (m2)-[:has_go {qualifier: 'enables', ref: 'GO_REF:1', evidence: 'ECO:0000314'}]->(goEndo)
            CREATE (m2)-[:has_go {qualifier: 'involved_in', ref: 'GO_REF:1', evidence: 'ECO:0000314'}]->(goProt)
            CREATE (m3)-[:has_go {qualifier: 'enables', ref: 'GO_REF:1', evidence: 'ECO:0000314'}]->(goCarb)
            CREATE (m1)-[:has_taxon]->(tHum)
            CREATE (m2)-[:has_taxon]->(tHum)
            CREATE (m3)-[:has_taxon]->(tRat)
            """;

    @BeforeAll
    static void startServer() {
        embeddedDatabaseServer = Neo4jBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.initial_default_database, BioRelation.DEFAULT_DATABASE_NAME)
                .withUnmanagedExtension("/biodb", BioRelation.class)
                .withFixture(FIXTURE)
                .build();
        httpClient = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stopServer() {
        if (embeddedDatabaseServer != null) {
            embeddedDatabaseServer.close();
        }
    }

    private HttpResponse<String> get(String path) throws Exception {
        URI uri = embeddedDatabaseServer.httpURI().resolve(path);
        HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void helloWorldReturnsExpectedGreeting() throws Exception {
        HttpResponse<String> resp = get("/biodb/helloworld");
        assertEquals(200, resp.statusCode());
        assertEquals("Hello World!", resp.body());
    }

    @Test
    void distanceEndpointsSupportTaxGoDirectionAndRoot() throws Exception {
        HttpResponse<String> taxResp = get("/biodb/distance/tax/9606/10114");
        assertEquals(200, taxResp.statusCode());
        JsonObject taxJson = Json.parse(taxResp.body()).asObject();
        assertEquals(2, taxJson.getInt("distance", -1));
        assertEquals("nodirection", taxJson.getString("type", ""));

        HttpResponse<String> dirResp = get("/biodb/distance/tax/9606/root/direction");
        assertEquals(200, dirResp.statusCode());
        JsonObject dirJson = Json.parse(dirResp.body()).asObject();
        assertEquals(2, dirJson.getInt("distance", -1));
        assertEquals("direction", dirJson.getString("type", ""));

        HttpResponse<String> goResp = get("/biodb/distance/go/GO:0004180/GO:0004866");
        assertEquals(200, goResp.statusCode());
        assertEquals(2, Json.parse(goResp.body()).asObject().getInt("distance", -1));

        HttpResponse<String> goRootResp = get("/biodb/distance/go/GO:0004180/root/direction");
        assertEquals(200, goRootResp.statusCode());
        assertEquals(2, Json.parse(goRootResp.body()).asObject().getInt("distance", -1));
    }

    @Test
    void pathEndpointsReturnExpectedNodes() throws Exception {
        HttpResponse<String> taxResp = get("/biodb/path/tax/9606/root");
        assertEquals(200, taxResp.statusCode());
        JsonArray taxArr = Json.parse(taxResp.body()).asArray();
        assertEquals(3, taxArr.size());
        assertEquals(9606, taxArr.get(0).asObject().getLong("id", -1));
        assertEquals(40674, taxArr.get(1).asObject().getLong("id", -1));
        assertEquals(1, taxArr.get(2).asObject().getLong("id", -1));

        HttpResponse<String> goResp = get("/biodb/path/go/GO:0004180/root");
        assertEquals(200, goResp.statusCode());
        JsonArray goArr = Json.parse(goResp.body()).asArray();
        assertEquals(3, goArr.size());
        assertEquals("GO:0004180", goArr.get(0).asObject().getString("acc", ""));
        assertEquals("GO:0008233", goArr.get(1).asObject().getString("acc", ""));
        assertEquals("GO:0003674", goArr.get(2).asObject().getString("acc", ""));
    }

    @Test
    void commonEndpointsReturnLcaForTaxAndGo() throws Exception {
        HttpResponse<String> taxResp = get("/biodb/common/tax/9606-10114");
        assertEquals(200, taxResp.statusCode());
        JsonObject taxLca = Json.parse(taxResp.body()).asObject();
        assertEquals(40674, taxLca.getLong("id", -1));
        assertEquals("Mammalia", taxLca.getString("scientific_name", ""));

        HttpResponse<String> goResp = get("/biodb/common/go/GO:0004180-GO:0004866");
        assertEquals(200, goResp.statusCode());
        JsonObject goLca = Json.parse(goResp.body()).asObject();
        assertEquals("GO:0008233", goLca.getString("acc", ""));

        HttpResponse<String> mixedResp = get("/biodb/common/go/GO:0004180-GO:0006508");
        assertEquals(400, mixedResp.statusCode());
    }

    @Test
    void leafNodesIncludeAnnotatedGoLeavesAndSingleDistanceField() throws Exception {
        HttpResponse<String> resp = get("/biodb/leafnodes/go/GO:0003674/distance");
        assertEquals(200, resp.statusCode());
        JsonArray arr = Json.parse(resp.body()).asArray();
        assertEquals(2, arr.size());

        Set<String> accs = new HashSet<>();
        for (int i = 0; i < arr.size(); i++) {
            JsonObject obj = arr.get(i).asObject();
            accs.add(obj.getString("acc", ""));
            assertEquals(2, obj.getInt("distance", -1));
            // Verify "distance" is emitted exactly once (no duplicate JSON keys)
            long distanceKeyCount = obj.names().stream().filter("distance"::equals).count();
            assertEquals(1, distanceKeyCount);
        }
        assertEquals(Set.of("GO:0004180", "GO:0004866"), accs);
    }

    @Test
    void relsEndpointsSupportAllNonRedMajorityAndAncestorLca() throws Exception {
        // nonred deduplicates GO:0006508 shared by Q96IY4 and P00734
        HttpResponse<String> nonredResp = get("/biodb/rels/go/Q96IY4-P00734/nonred");
        assertEquals(200, nonredResp.statusCode());
        JsonObject nonred = Json.parse(nonredResp.body()).asObject();
        assertEquals(2, nonred.get("molecular_function").asArray().size());
        assertEquals(1, nonred.get("biological_process").asArray().size());

        // ancestor computes LCA per term_type -> GO:0008233 for MF, GO:0006508 for BP
        HttpResponse<String> ancGoResp = get("/biodb/rels/go/Q96IY4-P00734/ancestor");
        assertEquals(200, ancGoResp.statusCode());
        JsonObject ancGo = Json.parse(ancGoResp.body()).asObject();
        assertEquals(1, ancGo.get("molecular_function").asArray().size());
        assertEquals("GO:0008233", ancGo.get("molecular_function").asArray().get(0).asObject().getString("acc", ""));
        assertEquals(1, ancGo.get("biological_process").asArray().size());
        assertEquals("GO:0006508", ancGo.get("biological_process").asArray().get(0).asObject().getString("acc", ""));

        // ancestor on tax across human (Q96IY4) and rat (P00999) -> Mammalia (40674)
        HttpResponse<String> ancTaxResp = get("/biodb/rels/tax/Q96IY4-P00999/ancestor");
        assertEquals(200, ancTaxResp.statusCode());
        JsonArray ancTax = Json.parse(ancTaxResp.body()).asArray();
        assertEquals(1, ancTax.size());
        assertEquals(40674, ancTax.get(0).asObject().getLong("taxid", -1));

        // majority across Q96IY4, P00734, P00999 (min=2): GO:0004180 (2) and GO:0006508 (2)
        HttpResponse<String> majResp = get("/biodb/rels/go/Q96IY4-P00734-P00999/majority");
        assertEquals(200, majResp.statusCode());
        JsonObject maj = Json.parse(majResp.body()).asObject();
        assertEquals(1, maj.get("molecular_function").asArray().size());
        assertEquals("GO:0004180", maj.get("molecular_function").asArray().get(0).asObject().getString("acc", ""));
    }

    @Test
    void invalidInputsReturnClean400And404() throws Exception {
        assertEquals(400, get("/biodb/distance/unknown/1/2").statusCode());
        assertEquals(400, get("/biodb/distance/tax/notanint/9606").statusCode());
        assertEquals(404, get("/biodb/distance/tax/9999999/9606").statusCode());
        assertEquals(404, get("/biodb/path/go/GO:9999999/root").statusCode());
        assertEquals(404, get("/biodb/leafnodes/go/GO:9999999").statusCode());
    }

    @Test
    void databaseQueryParamSelectsDatabaseAndReturns404WhenMissing() throws Exception {
        HttpResponse<String> okResp = get("/biodb/distance/tax/9606/10114?db=biorelation");
        assertEquals(200, okResp.statusCode());
        assertEquals(2, Json.parse(okResp.body()).asObject().getInt("distance", -1));

        HttpResponse<String> missingResp = get("/biodb/distance/tax/9606/10114?db=nonexistent");
        assertEquals(404, missingResp.statusCode());
        assertTrue(Json.parse(missingResp.body()).asObject().getString("error", "").contains("nonexistent"));
    }

    @Test
    void resolveDatabaseNameFollowsConfiguredPrecedence() {
        Config defaultConfig = Config.defaults();
        Config customConfig = Config.defaults(GraphDatabaseSettings.initial_default_database, "customdb");

        assertEquals("biorelation", BioRelation.resolveDatabaseName(defaultConfig, null, null, null, null));
        assertEquals("customdb", BioRelation.resolveDatabaseName(customConfig, null, null, null, null));
        assertEquals("envneo4j", BioRelation.resolveDatabaseName(customConfig, null, null, null, "envneo4j"));
        assertEquals("envbio", BioRelation.resolveDatabaseName(customConfig, null, null, "envbio", "envneo4j"));
        assertEquals("sysdb", BioRelation.resolveDatabaseName(customConfig, null, "sysdb", "envbio", "envneo4j"));
        assertEquals("paramdb", BioRelation.resolveDatabaseName(customConfig, "paramdb", "sysdb", "envbio", "envneo4j"));
    }

    @Test
    void customInitialDefaultDatabaseConfigIsUsedAutomatically() throws Exception {
        try (Neo4j customServer = Neo4jBuilders.newInProcessBuilder()
                .withConfig(GraphDatabaseSettings.initial_default_database, "custombio")
                .withUnmanagedExtension("/biodb", BioRelation.class)
                .withFixture(FIXTURE)
                .build()) {
            URI uri = customServer.httpURI().resolve("/biodb/distance/tax/9606/10114");
            HttpRequest request = HttpRequest.newBuilder(uri).GET().build();
            HttpResponse<String> resp = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(200, resp.statusCode());
            assertEquals(2, Json.parse(resp.body()).asObject().getInt("distance", -1));
        }
    }
}
