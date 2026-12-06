package cat.cau.neo4j.biorelation.rest;

import org.neo4j.graphalgo.BasicEvaluationContext;
import org.neo4j.graphalgo.EvaluationContext;
import org.neo4j.graphalgo.GraphAlgoFactory;
import org.neo4j.graphalgo.PathFinder;
import org.neo4j.graphdb.Direction;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Path;
import org.neo4j.graphdb.PathExpanders;
import org.neo4j.graphdb.RelationshipType;
import org.neo4j.graphdb.ResourceIterator;
import org.neo4j.graphdb.Result;
import org.neo4j.graphdb.Transaction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class BioRelationFunction {

    private static final Map<String, String> ROOT_GO = Map.of(
            "biological_process", "GO:0008150",
            "cellular_component", "GO:0005575",
            "molecular_function", "GO:0003674"
    );

    public Map<String, String> getRootGO() {
        return ROOT_GO;
    }

    public String getBaseGO(Node refNode) {
        Object termType = refNode.getProperty("term_type", null);
        if (termType == null) {
            return null;
        }
        return ROOT_GO.get(termType.toString());
    }

    public List<Node> getAllLeafNodes(String label, String property, String value, Transaction tx) {
        String query;
        Map<String, Object> params;

        if ("GO".equals(label) && "acc".equals(property)) {
            query = "MATCH (n:GO {acc: $val})<-[:is_a|part_of*]-(m:GO) "
                    + "WHERE NOT ((:GO)-[:is_a|part_of]->(m)) "
                    + "RETURN DISTINCT m";
            params = Map.of("val", value);
        } else if ("TAXID".equals(label) && "taxid".equals(property)) {
            query = "MATCH (n:TAXID {taxid: $val})<-[:has_parent*]-(m:TAXID) "
                    + "WHERE NOT ((:TAXID)-[:has_parent]->(m)) "
                    + "RETURN DISTINCT m";
            params = Map.of("val", Integer.parseInt(value));
        } else {
            throw new IllegalArgumentException("Unsupported label/property: " + label + "." + property);
        }

        List<Node> leafNodes = new ArrayList<>();
        try (Result result = tx.execute(query, params)) {
            ResourceIterator<Node> nodeColumn = result.columnAs("m");
            while (nodeColumn.hasNext()) {
                leafNodes.add(nodeColumn.next());
            }
        }
        return leafNodes;
    }

    public List<Node> getLinkedNodes(String baselabel, String label, String property, String value,
                                     String relation, String distinct, Transaction tx) {
        if (!"MOL".equals(baselabel) || !"id".equals(property)) {
            throw new IllegalArgumentException("Unsupported base label/property: " + baselabel + "." + property);
        }

        String distinctClause = "distinct".equals(distinct) ? "DISTINCT " : "";
        String query;
        if ("GO".equals(label) && "has_go".equals(relation)) {
            query = "MATCH (n:MOL {id: $val})-[:has_go]->(m:GO) RETURN " + distinctClause + "m";
        } else if ("TAXID".equals(label) && "has_taxon".equals(relation)) {
            query = "MATCH (n:MOL {id: $val})-[:has_taxon]->(m:TAXID) RETURN " + distinctClause + "m";
        } else {
            throw new IllegalArgumentException("Unsupported target/relation: " + label + "/" + relation);
        }

        List<Node> linkedNodes = new ArrayList<>();
        try (Result result = tx.execute(query, Map.of("val", value))) {
            ResourceIterator<Node> nodeColumn = result.columnAs("m");
            while (nodeColumn.hasNext()) {
                linkedNodes.add(nodeColumn.next());
            }
        }
        return linkedNodes;
    }

    public List<Integer> calcDistanceNodes(List<Node> nodes, Node queryNode, String type,
                                           Transaction tx, GraphDatabaseService db) {
        List<Integer> distances = new ArrayList<>(nodes.size());
        for (Node target : nodes) {
            distances.add(shortestDistance(queryNode, target, 100, type, "nodirection", tx, db));
        }
        return distances;
    }

    private PathFinder<Path> buildShortestPathFinder(EvaluationContext context, int maxDepth,
                                                     String type, String direction) {
        if ("go".equals(type)) {
            RelationshipType isA = RelationshipType.withName("is_a");
            RelationshipType partOf = RelationshipType.withName("part_of");
            if ("direction".equals(direction)) {
                return GraphAlgoFactory.shortestPath(
                        context,
                        PathExpanders.forTypesAndDirections(isA, Direction.OUTGOING, partOf, Direction.OUTGOING),
                        maxDepth
                );
            }
            return GraphAlgoFactory.shortestPath(
                    context,
                    PathExpanders.forTypesAndDirections(isA, Direction.BOTH, partOf, Direction.BOTH),
                    maxDepth
            );
        }

        RelationshipType hasParent = RelationshipType.withName("has_parent");
        if ("direction".equals(direction)) {
            return GraphAlgoFactory.shortestPath(
                    context,
                    PathExpanders.forTypeAndDirection(hasParent, Direction.OUTGOING),
                    maxDepth
            );
        }
        return GraphAlgoFactory.shortestPath(
                context,
                PathExpanders.forType(hasParent),
                maxDepth
        );
    }

    public int shortestDistance(Node source, Node target, int maxDepth, String type, String direction,
                                Transaction tx, GraphDatabaseService db) {
        if (source.getElementId().equals(target.getElementId())) {
            return 0;
        }

        EvaluationContext context = new BasicEvaluationContext(tx, db);
        PathFinder<Path> finder = buildShortestPathFinder(context, maxDepth, type, direction);

        int best = maxDepth;
        for (Path path : finder.findAllPaths(source, target)) {
            int hopLength = path.length();
            if (hopLength < best) {
                best = hopLength;
            }
        }
        return best;
    }

    public List<Node> shortestPathNodes(Node source, Node target, int maxDepth, String type, String direction,
                                        Transaction tx, GraphDatabaseService db) {
        if (source.getElementId().equals(target.getElementId())) {
            return List.of(source);
        }

        EvaluationContext context = new BasicEvaluationContext(tx, db);
        PathFinder<Path> finder = buildShortestPathFinder(context, maxDepth, type, direction);

        List<Node> bestNodes = new ArrayList<>();
        int bestLength = Integer.MAX_VALUE;

        for (Path path : finder.findAllPaths(source, target)) {
            int hopLength = path.length();
            if (hopLength < bestLength) {
                bestLength = hopLength;
                bestNodes = new ArrayList<>();
                for (Node n : path.nodes()) {
                    bestNodes.add(n);
                }
            }
        }
        return bestNodes;
    }

    /**
     * Computes the lowest common ancestor (LCA) of {@code nodes} with respect to {@code rootNode}
     * by intersecting shortest paths from each node upward to {@code rootNode}.
     */
    public Node findLCA(List<Node> nodes, Node rootNode, int maxDepth, String type,
                        Transaction tx, GraphDatabaseService db) {
        if (nodes == null || nodes.isEmpty() || rootNode == null) {
            return null;
        }
        if (nodes.size() == 1) {
            return nodes.get(0);
        }

        List<List<Node>> paths = new ArrayList<>(nodes.size());
        for (Node node : nodes) {
            List<Node> path = shortestPathNodes(node, rootNode, maxDepth, type, "direction", tx, db);
            if (path.isEmpty()) {
                path = shortestPathNodes(node, rootNode, maxDepth, type, "nodirection", tx, db);
            }
            if (path.isEmpty()) {
                return null;
            }
            paths.add(path);
        }

        List<Node> common = new ArrayList<>(paths.get(0));
        for (int p = 1; p < paths.size(); p++) {
            List<Node> compare = paths.get(p);
            List<Node> nextCommon = null;

            outer:
            for (Node rNode : common) {
                String rId = rNode.getElementId();
                for (int c = 0; c < compare.size(); c++) {
                    if (rId.equals(compare.get(c).getElementId())) {
                        nextCommon = new ArrayList<>(compare.subList(c, compare.size()));
                        break outer;
                    }
                }
            }

            if (nextCommon == null || nextCommon.isEmpty()) {
                return null;
            }
            common = nextCommon;
        }

        return common.get(0);
    }
}
