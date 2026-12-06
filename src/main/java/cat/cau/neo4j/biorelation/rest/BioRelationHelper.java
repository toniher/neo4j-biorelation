package cat.cau.neo4j.biorelation.rest;

import com.eclipsesource.json.JsonArray;
import com.eclipsesource.json.JsonObject;
import org.neo4j.graphdb.GraphDatabaseService;
import org.neo4j.graphdb.Label;
import org.neo4j.graphdb.Node;
import org.neo4j.graphdb.Transaction;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class BioRelationHelper {

    // NOTE: all methods that read Node properties must be called while a Neo4j
    // transaction is open on the current thread (Neo4j 5 entities are
    // transaction-scoped). The REST resource opens a single transaction per
    // request and these helpers operate within it.

    public JsonObject nodeToJson(Node node) {
        JsonObject jsonObject = new JsonObject();
        for (String prop : node.getPropertyKeys()) {
            addValueFromProp(jsonObject, node, prop);
        }
        return jsonObject;
    }

    public JsonArray arrayListNodes2JSON(List<Node> nodes) {
        JsonArray jsonArray = new JsonArray();
        for (Node node : nodes) {
            jsonArray.add(nodeToJson(node));
        }
        return jsonArray;
    }

    public JsonObject arrayListNodes2JSONkeyRoot(List<Node> nodes, String keyRoot) {
        JsonObject jsonRoot = new JsonObject();
        for (Node node : nodes) {
            JsonObject jsonObject = nodeToJson(node);
            Object rootVal = node.getProperty(keyRoot, null);
            String groupKey = rootVal != null ? rootVal.toString() : "undefined";

            JsonArray groupArray;
            if (jsonRoot.get(groupKey) == null) {
                groupArray = new JsonArray();
                jsonRoot.add(groupKey, groupArray);
            } else {
                groupArray = jsonRoot.get(groupKey).asArray();
            }
            groupArray.add(jsonObject);
        }
        return jsonRoot;
    }

    public JsonArray arrayListNodes2JSONextraInt(List<Node> nodes, List<Integer> extraValues, String extraKey) {
        JsonArray jsonArray = new JsonArray();
        for (int i = 0; i < nodes.size(); i++) {
            JsonObject jsonObject = nodeToJson(nodes.get(i));
            jsonObject.add(extraKey, extraValues.get(i));
            jsonArray.add(jsonObject);
        }
        return jsonArray;
    }

    private void addValueFromProp(JsonObject jsonObject, Node node, String prop) {
        Object propValue = node.getProperty(prop, null);
        if (propValue == null) {
            return;
        }

        if (propValue.getClass().isArray()) {
            JsonArray jsonArray = new JsonArray();
            int len = Array.getLength(propValue);
            for (int i = 0; i < len; i++) {
                addTypedValue(jsonArray, Array.get(propValue, i));
            }
            jsonObject.add(prop, jsonArray);
        } else {
            addTypedValue(jsonObject, prop, propValue);
        }
    }

    private void addTypedValue(JsonObject jsonObject, String prop, Object value) {
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            jsonObject.add(prop, ((Number) value).longValue());
        } else if (value instanceof Double || value instanceof Float) {
            jsonObject.add(prop, ((Number) value).doubleValue());
        } else if (value instanceof Boolean) {
            jsonObject.add(prop, (Boolean) value);
        } else {
            jsonObject.add(prop, value.toString());
        }
    }

    private void addTypedValue(JsonArray jsonArray, Object value) {
        if (value == null) {
            return;
        }
        if (value instanceof Long || value instanceof Integer || value instanceof Short || value instanceof Byte) {
            jsonArray.add(((Number) value).longValue());
        } else if (value instanceof Double || value instanceof Float) {
            jsonArray.add(((Number) value).doubleValue());
        } else if (value instanceof Boolean) {
            jsonArray.add((Boolean) value);
        } else {
            jsonArray.add(value.toString());
        }
    }

    public static boolean allElementsTheSame(String[] array) {
        if (array.length == 0) {
            return true;
        }
        String first = array[0];
        if (first == null) {
            return false;
        }
        for (String element : array) {
            if (!first.equals(element)) {
                return false;
            }
        }
        return true;
    }

    public List<Node> nonRedundantArrayNodeList(List<Node> inputList) {
        Set<String> seen = new LinkedHashSet<>();
        List<Node> output = new ArrayList<>();
        for (Node node : inputList) {
            if (seen.add(node.getElementId())) {
                output.add(node);
            }
        }
        return output;
    }

    public List<Node> minArrayNodeList(List<Node> inputList, int min) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, Node> nodesById = new LinkedHashMap<>();

        for (Node node : inputList) {
            String elementId = node.getElementId();
            counts.merge(elementId, 1, Integer::sum);
            nodesById.putIfAbsent(elementId, node);
        }

        List<Node> output = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() >= min) {
                output.add(nodesById.get(entry.getKey()));
            }
        }
        return output;
    }

    /**
     * Computes the LCA per GO {@code term_type} (for {@code type="go"}) or a single taxonomy LCA
     * (for {@code type="tax"}) across all unique nodes in {@code inputList}.
     */
    public List<Node> ancestorArrayNodeList(List<Node> inputList, String type, BioRelationFunction func,
                                            Transaction tx, GraphDatabaseService db) {
        List<Node> uniqueNodes = nonRedundantArrayNodeList(inputList);
        List<Node> output = new ArrayList<>();
        if (uniqueNodes.isEmpty()) {
            return output;
        }

        if ("go".equals(type)) {
            Map<String, List<Node>> byTermType = new LinkedHashMap<>();
            for (Node node : uniqueNodes) {
                Object termTypeObj = node.getProperty("term_type", null);
                if (termTypeObj != null) {
                    byTermType.computeIfAbsent(termTypeObj.toString(), k -> new ArrayList<>()).add(node);
                }
            }

            Label goLabel = Label.label("GO");
            Map<String, String> rootGO = func.getRootGO();
            for (Map.Entry<String, List<Node>> entry : byTermType.entrySet()) {
                String rootAcc = rootGO.get(entry.getKey());
                if (rootAcc == null) {
                    continue;
                }
                Node rootNode = tx.findNode(goLabel, "acc", rootAcc);
                Node lca = func.findLCA(entry.getValue(), rootNode, 100, "go", tx, db);
                if (lca != null) {
                    output.add(lca);
                }
            }
        } else {
            Node rootTax = tx.findNode(Label.label("TAXID"), "taxid", 1);
            Node lca = func.findLCA(uniqueNodes, rootTax, 100, "tax", tx, db);
            if (lca != null) {
                output.add(lca);
            }
        }

        return output;
    }
}
