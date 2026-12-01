package restudio.resync.flow.type;

import java.util.List;

public final class TypeCompatibility {
    private TypeCompatibility() {}

    public static boolean directlyAssignable(TypeExpr source, TypeExpr target) {
        if (source.equals(target) || typeVariable(source) || typeVariable(target) || builtin(target, "any")
            || builtin(target, "string")
            || builtin(source, "any")) {
            return true;
        }
        if (source instanceof TypeExpr.Named sourceNamed && target instanceof TypeExpr.Named targetNamed) {
            if (sourceNamed.reference().equals(targetNamed.reference())) {
                return sourceNamed.arguments().size() == targetNamed.arguments().size()
                    && indexesAssignable(sourceNamed.arguments(), targetNamed.arguments());
            }
            return builtinSubtype(sourceNamed.reference(), targetNamed.reference());
        }
        if (source instanceof TypeExpr.ListType sourceList && target instanceof TypeExpr.ListType targetList) {
            return directlyAssignable(sourceList.element(), targetList.element());
        }
        if (source instanceof TypeExpr.OptionalType sourceOptional && target instanceof TypeExpr.OptionalType targetOptional) {
            return directlyAssignable(sourceOptional.element(), targetOptional.element());
        }
        if (source instanceof TypeExpr.MapType sourceMap && target instanceof TypeExpr.MapType targetMap) {
            return directlyAssignable(sourceMap.key(), targetMap.key())
                && directlyAssignable(sourceMap.value(), targetMap.value());
        }
        if (source instanceof TypeExpr.TupleType sourceTuple && target instanceof TypeExpr.TupleType targetTuple) {
            return sourceTuple.elements().size() == targetTuple.elements().size()
                && indexesAssignable(sourceTuple.elements(), targetTuple.elements());
        }
        if (source instanceof TypeExpr.ResultType sourceResult && target instanceof TypeExpr.ResultType targetResult) {
            return directlyAssignable(sourceResult.success(), targetResult.success())
                && directlyAssignable(sourceResult.failure(), targetResult.failure());
        }
        return false;
    }

    private static boolean indexesAssignable(List<TypeExpr> source, List<TypeExpr> target) {
        for (int index = 0; index < source.size(); index++) {
            if (!directlyAssignable(source.get(index), target.get(index))) {
                return false;
            }
        }
        return true;
    }

    private static boolean typeVariable(TypeExpr type) {
        return type instanceof TypeExpr.Named named && "type".equals(named.reference().ownerId())
            && named.arguments().isEmpty();
    }

    private static boolean builtin(TypeExpr type, String id) {
        return type instanceof TypeExpr.Named named && "builtin".equals(named.reference().ownerId())
            && id.equals(named.reference().localId()) && named.arguments().isEmpty();
    }

    private static boolean builtinSubtype(TypeReference source, TypeReference target) {
        if (!"builtin".equals(source.ownerId()) || !"builtin".equals(target.ownerId())) {
            return false;
        }
        String current = source.localId();
        while ((current = builtinParent(current)) != null) {
            if (current.equals(target.localId())) {
                return true;
            }
        }
        return false;
    }

    private static String builtinParent(String type) {
        return switch (type) {
            case "player" -> "living_entity";
            case "living_entity" -> "entity";
            case "integer", "float", "instant", "duration", "seed" -> "number";
            case "itemstack" -> "item";
            case "item" -> "material";
            case "location", "vector2", "vector3" -> "vector";
            case "function", "flow_id", "command_id", "custom_content_id", "gui_id", "scoreboard_id", "tab_id",
                 "chat_id", "motd_profile_id", "message_rule_id", "recipe_id", "text_template_id",
                 "advancement_tree_id", "dialog_id", "trade_profile_id", "npc_id", "loot_table_id", "worldgen_id",
                 "component", "worldgen_feature", "worldgen_features", "worldgen_structures", "worldgen_spawns" -> "string";
            case "function_definition", "command_definition" -> "flow_definition";
            case "variable_reference", "timer_reference", "schedule_reference", "permission_track", "gui_session",
                 "sidebar_session", "tab_application", "merchant", "trade_session", "placed_content", "structure",
                 "worldgen_project", "player_identity", "network_node", "network_route" -> "resource_reference";
            case "rgb_color" -> "color";
            case "worldgen_job" -> "job_reference";
            default -> null;
        };
    }
}
