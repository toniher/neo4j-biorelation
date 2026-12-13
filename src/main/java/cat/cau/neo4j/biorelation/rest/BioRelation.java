package cat.cau.neo4j.biorelation.rest;

import com.eclipsesource.json.JsonArray;
import com.eclipsesource.json.JsonObject;
import org.neo4j.configuration.Config;
import org.neo4j.configuration.GraphDatabaseSettings;
import org.neo4j.dbms.api.DatabaseManagementService;
import org.neo4j.dbms.api.DatabaseNotFoundException;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;

// Neo4j 5.26 ships jakarta.ws.rs-api 2.1.x, whose Java package is still
// javax.ws.rs (the package was renamed to jakarta.ws.rs only in the 3.0 API).
import javax.ws.rs.GET;
import javax.ws.rs.Path;
import javax.ws.rs.PathParam;
import javax.ws.rs.QueryParam;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Path("/")
public class BioRelation {

    public static final String DEFAULT_DATABASE_NAME = "biorelation";
    static final String DB_SYSTEM_PROPERTY = "biorelation.database";
    static final String DB_ENV_VAR = "BIORELATION_DATABASE";
    static final String NEO4J_DB_ENV_VAR = "NEO4J_DATABASE";
    private static final int MAX_DEPTH = 100;

    static String resolveDatabaseName(Config config, String dbParam) {
        return resolveDatabaseName(
                config,
                dbParam,
                System.getProperty(DB_SYSTEM_PROPERTY),
                System.getenv(DB_ENV_VAR),
                System.getenv(NEO4J_DB_ENV_VAR));
    }

    static String resolveDatabaseName(Config config, String dbParam,
                                      String sysProp, String bioEnv, String neo4jEnv) {
        if (isNonBlank(dbParam)) {
            return dbParam.trim();
        }
        if (isNonBlank(sysProp)) {
            return sysProp.trim();
        }
        if (isNonBlank(bioEnv)) {
            return bioEnv.trim();
        }
        if (isNonBlank(neo4jEnv)) {
            return neo4jEnv.trim();
        }
        if (config != null && config.isExplicitlySet(GraphDatabaseSettings.initial_default_database)) {
            String configured = config.get(GraphDatabaseSettings.initial_default_database);
            if (isNonBlank(configured)) {
                return configured.trim();
            }
        }
        return DEFAULT_DATABASE_NAME;
    }

    private static boolean isNonBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static Response errorResponse(Response.Status status, String message) {
        String body = new JsonObject().add("error", message).toString();
        return Response.status(status).entity(body).type(MediaType.APPLICATION_JSON).build();
    }

    private static boolean isSupportedType(String type) {
        return "go".equals(type) || "tax".equals(type);
    }

    private static Integer parseTaxId(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static JsonObject formatGONode(Node node) {
        return new JsonObject()
                .add("acc", propString(node, "acc"))
                .add("term_type", propString(node, "term_type"))
                .add("name", propString(node, "name"))
                .add("definition", propString(node, "definition"));
    }

    private static JsonObject formatTaxNode(Node node) {
        Object taxidProp = node.getProperty("taxid", null);
        long taxid = taxidProp instanceof Number
                ? ((Number) taxidProp).longValue()
                : Long.parseLong(taxidProp.toString());
        return new JsonObject()
                .add("id", taxid)
                .add("scientific_name", propString(node, "scientific_name"))
                .add("rank", propString(node, "rank"));
    }

    private static String propString(Node node, String key) {
        Object val = node.getProperty(key, null);
        return val != null ? val.toString() : "";
    }

    @GET
    @Path("/helloworld")
    public String helloWorld() {
        return "Hello World!";
    }

    @GET
    @Path("/distance/{type}/{acc1}/{acc2}{dirout: (/[^/]+?)?}")
    public Response getCommonTaxDistance(@PathParam("type") String type,
                                         @PathParam("acc1") String acc1,
                                         @PathParam("acc2") String acc2,
                                         @PathParam("dirout") String dirout,
                                         @QueryParam("db") String dbParam,
                                         @Context DatabaseManagementService dbms,
                                         @Context Config config) {
        if (!isSupportedType(type)) {
            return errorResponse(Response.Status.BAD_REQUEST, "Unsupported type: " + type + " (expected 'go' or 'tax')");
        }

        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        String direction = "/direction".equals(dirout) ? "direction" : "nodirection";
        BioRelationFunction func = new BioRelationFunction();

        int distance;
        try (Transaction tx = db.beginTx()) {
            Node node1;
            Node node2;

            if ("go".equals(type)) {
                Label label = Label.label("GO");
                node1 = tx.findNode(label, "acc", acc1);
                if (node1 == null) {
                    return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + acc1);
                }
                if ("root".equals(acc2)) {
                    String baseGO = func.getBaseGO(node1);
                    node2 = baseGO != null ? tx.findNode(label, "acc", baseGO) : null;
                } else {
                    node2 = tx.findNode(label, "acc", acc2);
                }
                if (node2 == null) {
                    return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + acc2);
                }
            } else {
                Label label = Label.label("TAXID");
                Integer tax1 = parseTaxId(acc1);
                Integer tax2 = "root".equals(acc2) ? 1 : parseTaxId(acc2);
                if (tax1 == null || tax2 == null) {
                    return errorResponse(Response.Status.BAD_REQUEST, "Invalid taxonomy ID");
                }
                node1 = tx.findNode(label, "taxid", tax1);
                if (node1 == null) {
                    return errorResponse(Response.Status.NOT_FOUND, "TAXID node not found: " + acc1);
                }
                node2 = tx.findNode(label, "taxid", tax2);
                if (node2 == null) {
                    return errorResponse(Response.Status.NOT_FOUND, "TAXID node not found: " + acc2);
                }
            }

            distance = func.shortestDistance(node1, node2, MAX_DEPTH, type, direction, tx, db);
            tx.commit();
        }

        String jsonStr = new JsonObject().add("distance", distance).add("type", direction).toString();
        return Response.ok(jsonStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/path/go/{acc1}/{acc2}")
    public Response getCommonGOPath(@PathParam("acc1") String acc1,
                                    @PathParam("acc2") String acc2,
                                    @QueryParam("db") String dbParam,
                                    @Context DatabaseManagementService dbms,
                                    @Context Config config) {
        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        Label label = Label.label("GO");
        BioRelationFunction func = new BioRelationFunction();

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            Node node1 = tx.findNode(label, "acc", acc1);
            if (node1 == null) {
                return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + acc1);
            }

            Node node2;
            if ("root".equals(acc2)) {
                String baseGO = func.getBaseGO(node1);
                node2 = baseGO != null ? tx.findNode(label, "acc", baseGO) : null;
            } else {
                node2 = tx.findNode(label, "acc", acc2);
            }
            if (node2 == null) {
                return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + acc2);
            }

            List<Node> pathNodes = func.shortestPathNodes(node1, node2, MAX_DEPTH, "go", "nodirection", tx, db);
            JsonArray jsonArray = new JsonArray();
            for (Node n : pathNodes) {
                jsonArray.add(formatGONode(n));
            }
            outputStr = jsonArray.toString();
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/common/go/{list}")
    public Response getCommonGO(@PathParam("list") String list,
                                @QueryParam("db") String dbParam,
                                @Context DatabaseManagementService dbms,
                                @Context Config config) {
        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        Label label = Label.label("GO");
        BioRelationFunction func = new BioRelationFunction();

        String[] arrayIDs = list.split("-", -1);
        if (arrayIDs.length == 0 || list.isEmpty()) {
            return errorResponse(Response.Status.BAD_REQUEST, "Empty GO accession list");
        }

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            List<Node> nodes = new ArrayList<>(arrayIDs.length);
            String[] termTypes = new String[arrayIDs.length];

            for (int i = 0; i < arrayIDs.length; i++) {
                Node node = tx.findNode(label, "acc", arrayIDs[i]);
                if (node == null) {
                    return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + arrayIDs[i]);
                }
                nodes.add(node);
                termTypes[i] = propString(node, "term_type");
            }

            if (!BioRelationHelper.allElementsTheSame(termTypes)) {
                return errorResponse(Response.Status.BAD_REQUEST, "All GO terms must share the same term_type");
            }

            Map<String, String> rootGO = func.getRootGO();
            String rootAcc = rootGO.get(termTypes[0]);
            Node rootNode = rootAcc != null ? tx.findNode(label, "acc", rootAcc) : null;
            if (rootNode == null) {
                return errorResponse(Response.Status.NOT_FOUND, "Root GO node not found for term_type: " + termTypes[0]);
            }

            Node lcaNode = func.findLCA(nodes, rootNode, MAX_DEPTH, "go", tx, db);
            if (lcaNode == null) {
                return errorResponse(Response.Status.NOT_FOUND, "No common GO ancestor found");
            }

            outputStr = formatGONode(lcaNode).toString();
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/path/tax/{acc1}/{acc2}")
    public Response getCommonTaxPath(@PathParam("acc1") String acc1,
                                     @PathParam("acc2") String acc2,
                                     @QueryParam("db") String dbParam,
                                     @Context DatabaseManagementService dbms,
                                     @Context Config config) {
        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        Integer tax1 = parseTaxId(acc1);
        Integer tax2 = "root".equals(acc2) ? 1 : parseTaxId(acc2);
        if (tax1 == null || tax2 == null) {
            return errorResponse(Response.Status.BAD_REQUEST, "Invalid taxonomy ID");
        }

        Label label = Label.label("TAXID");
        BioRelationFunction func = new BioRelationFunction();

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            Node node1 = tx.findNode(label, "taxid", tax1);
            if (node1 == null) {
                return errorResponse(Response.Status.NOT_FOUND, "TAXID node not found: " + acc1);
            }
            Node node2 = tx.findNode(label, "taxid", tax2);
            if (node2 == null) {
                return errorResponse(Response.Status.NOT_FOUND, "TAXID node not found: " + acc2);
            }

            List<Node> pathNodes = func.shortestPathNodes(node1, node2, MAX_DEPTH, "tax", "nodirection", tx, db);
            JsonArray jsonArray = new JsonArray();
            for (Node n : pathNodes) {
                jsonArray.add(formatTaxNode(n));
            }
            outputStr = jsonArray.toString();
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/common/tax/{list}")
    public Response getCommonTax(@PathParam("list") String list,
                                 @QueryParam("db") String dbParam,
                                 @Context DatabaseManagementService dbms,
                                 @Context Config config) {
        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        Label label = Label.label("TAXID");
        BioRelationFunction func = new BioRelationFunction();

        String[] arrayIDs = list.split("-", -1);
        if (arrayIDs.length == 0 || list.isEmpty()) {
            return errorResponse(Response.Status.BAD_REQUEST, "Empty taxonomy ID list");
        }

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            Node baseNode = tx.findNode(label, "taxid", 1);
            if (baseNode == null) {
                return errorResponse(Response.Status.NOT_FOUND, "Root TAXID node (1) not found");
            }

            List<Node> nodes = new ArrayList<>(arrayIDs.length);
            for (String rawId : arrayIDs) {
                Integer taxId = parseTaxId(rawId);
                if (taxId == null) {
                    return errorResponse(Response.Status.BAD_REQUEST, "Invalid taxonomy ID: " + rawId);
                }
                Node node = tx.findNode(label, "taxid", taxId);
                if (node == null) {
                    return errorResponse(Response.Status.NOT_FOUND, "TAXID node not found: " + rawId);
                }
                nodes.add(node);
            }

            Node lcaNode = func.findLCA(nodes, baseNode, MAX_DEPTH, "tax", tx, db);
            if (lcaNode == null) {
                return errorResponse(Response.Status.NOT_FOUND, "No common taxonomy ancestor found");
            }

            outputStr = formatTaxNode(lcaNode).toString();
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/leafnodes/go/{acc}")
    public Response getLeafNodesGO(@PathParam("acc") String value,
                                   @QueryParam("db") String dbParam,
                                   @Context DatabaseManagementService dbms,
                                   @Context Config config) {
        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        BioRelationHelper helper = new BioRelationHelper();
        BioRelationFunction func = new BioRelationFunction();

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            Node queryNode = tx.findNode(Label.label("GO"), "acc", value);
            if (queryNode == null) {
                return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + value);
            }
            List<Node> leafNodes = func.getAllLeafNodes("GO", "acc", value, tx);
            outputStr = helper.arrayListNodes2JSON(leafNodes).toString();
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/leafnodes/go/{acc}/distance")
    public Response getLeafNodesGODistance(@PathParam("acc") String value,
                                           @QueryParam("db") String dbParam,
                                           @Context DatabaseManagementService dbms,
                                           @Context Config config) {
        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        BioRelationHelper helper = new BioRelationHelper();
        BioRelationFunction func = new BioRelationFunction();

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            Node queryNode = tx.findNode(Label.label("GO"), "acc", value);
            if (queryNode == null) {
                return errorResponse(Response.Status.NOT_FOUND, "GO node not found: " + value);
            }
            List<Node> leafNodes = func.getAllLeafNodes("GO", "acc", value, tx);
            List<Integer> distanceNodes = func.calcDistanceNodes(leafNodes, queryNode, "go", tx, db);
            outputStr = helper.arrayListNodes2JSONextraInt(leafNodes, distanceNodes, "distance").toString();
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }

    @GET
    @Path("/rels/{type}/{list}{method: (/[^/]+?)?}")
    public Response getRelations(@PathParam("type") String type,
                                 @PathParam("list") String list,
                                 @PathParam("method") String methStr,
                                 @QueryParam("db") String dbParam,
                                 @Context DatabaseManagementService dbms,
                                 @Context Config config) {
        if (!isSupportedType(type)) {
            return errorResponse(Response.Status.BAD_REQUEST, "Unsupported type: " + type + " (expected 'go' or 'tax')");
        }

        String dbName = resolveDatabaseName(config, dbParam);
        GraphDatabaseService db;
        try {
            db = dbms.database(dbName);
        } catch (DatabaseNotFoundException e) {
            return errorResponse(Response.Status.NOT_FOUND, "Database not found: " + dbName);
        }
        String label = "go".equals(type) ? "GO" : "TAXID";
        String relType = "go".equals(type) ? "has_go" : "has_taxon";

        String[] arrayAcc = list.split("-", -1);
        BioRelationHelper helper = new BioRelationHelper();
        BioRelationFunction func = new BioRelationFunction();

        String method = "all";
        if (methStr != null && methStr.startsWith("/")) {
            method = methStr.replace("/", "");
            if (method.isEmpty()) {
                method = "all";
            }
        }

        String outputStr;
        try (Transaction tx = db.beginTx()) {
            List<Node> listNodes = new ArrayList<>();
            for (String acc : arrayAcc) {
                listNodes.addAll(func.getLinkedNodes("MOL", label, "id", acc, relType, "distinct", tx));
            }

            if (!"all".equals(method)) {
                if ("nonred".equals(method)) {
                    listNodes = helper.nonRedundantArrayNodeList(listNodes);
                } else if ("ancestor".equals(method)) {
                    listNodes = helper.ancestorArrayNodeList(listNodes, type, func, tx, db);
                } else {
                    int min = Math.max(1, (arrayAcc.length + 1) / 2);
                    listNodes = helper.minArrayNodeList(listNodes, min);
                }
            }

            if ("go".equals(type)) {
                outputStr = helper.arrayListNodes2JSONkeyRoot(listNodes, "term_type").toString();
            } else {
                outputStr = helper.arrayListNodes2JSON(listNodes).toString();
            }
            tx.commit();
        }

        return Response.ok(outputStr, MediaType.APPLICATION_JSON).build();
    }
}
