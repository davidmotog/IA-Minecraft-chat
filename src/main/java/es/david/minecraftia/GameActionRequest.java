package es.david.minecraftia;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

record GameActionRequest(Kind kind, String label, Counterpart counterpart, boolean includeOrigin, Icon icon) {
    enum Kind {
        MARKER("minecraftia.action.marker"),
        DEATH("minecraftia.action.death"),
        RETURN("minecraftia.action.return"),
        RETURN_THERE("minecraftia.action.return");

        final String permission;
        Kind(String permission) { this.permission = permission; }
    }

    enum Icon { POINT, TREE, TRIDENT, CAUTION }
    enum Counterpart { NONE, NETHER, OVERWORLD }

    private static final String OVERWORLD = "(?:overw[oó]r?ld|mundo principal|superficie)";
    private static final String DIMENSION = "(nether|" + OVERWORLD + ")";
    private static final String SAVE = "(?:guarda(?:r)?|registra(?:r)?|a[nñ]ad(?:e|ir))";
    private static final String POSITION = "(?:en )?(?:aqu[ií]|este (?:sitio|punto)|donde estoy|"
            + "(?:mi|la) (?:posici[oó]n|ubicaci[oó]n)(?: actual)?)";
    private static final Pattern FROM_NETHER = Pattern.compile(
            "^(?:" + SAVE + "|marca|pon(?:me)?)(?: un marcador)? en mi posici[oó]n (?:del|en el) nether"
                    + " y (?:su equivalente|las coordenadas equivalentes) en (?:el |la )?"
                    + OVERWORLD + "(?:,? (?:como |con el nombre )?(.*))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final Pattern MARK = Pattern.compile(
            "^(?:marca(?:r)?|pon(?:me)? (?:un )?(?:marcador|icono)|" + SAVE + "(?: (?:un )?marcador"
                    + "|(?= " + POSITION + "(?: |:|$))))(?:(?:\\s*:\\s*|\\s+)(.*))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern PREFIX = Pattern.compile(
            "^(?:(?:en )?(?:ambos mapas|(?:bluemaps? y dynmaps?|dynmaps? y bluemaps?))\\s*,?\\s*(?:y pon\\s+)?|"
                    + "(?:" + POSITION + "|como|con el nombre|y pon(?:le)?)(?:\\s*:\\s*|\\s+|$))+",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final String ONLY = "(?:s[oó]lo|solamente|[uú]nicamente)";
    private static final Pattern TARGET_ONLY = Pattern.compile(
            "^(?:(?:pero(?: " + ONLY + ")?|" + ONLY + ") )?en "
                    + "(?:(?:el |las |su |sus )?(?:punto |coordenadas )?equivalentes? (?:en |de |del ))?"
                    + "(?:el |la )?" + DIMENSION + "(?:(?:\\s*:\\s*|,? )(.*))?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern UNRECOGNIZED_TARGET = Pattern.compile("^(?:pero |" + ONLY + " en |en (?:el )?equivalente )",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern EQUIVALENT = Pattern.compile(
            "\\s+(?:(?:y\\s+)?(?:tambi[eé]n|lo mismo|su equivalente)\\s+|y\\s+)en (?:el |la )?" + DIMENSION
                    + "(?: en (?:las )?coordenadas equivalentes)?[.!]?$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern ICON = Pattern.compile("\\s+con icono de\\s+([\\p{L} ]+)$",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    private static final Pattern LABEL = Pattern.compile("[\\p{L}\\p{M}\\p{N} .,·_’'()!?¡¿/\\-]{1,80}");

    static GameActionRequest parse(String input) {
        String clean = input.strip().replaceAll("\\s+", " ");
        String normalized = RecipeBook.normalize(clean).replaceAll("^[¿¡, ]+|[?!., ]+$", "");
        if (normalized.matches("(?:te sabes |dime )?(?:las coordenadas de )?donde (?:he muerto|mori|me mori)"
                + "|(?:dime )?(?:las coordenadas de )?mi ultima muerte")) {
            return new GameActionRequest(Kind.DEATH, "", Counterpart.NONE, true, Icon.POINT);
        }
        if (normalized.matches("(?:llevame|teletransportame|teletrasportame|vuelve|volver|regresa) "
                + "(?:a mi ultima muerte|a donde mori|a donde he muerto|al punto de mi ultima muerte)(?: por favor| plis)?")) {
            return new GameActionRequest(Kind.RETURN, "", Counterpart.NONE, true, Icon.POINT);
        }
        if (normalized.matches("(?:llevame|teletransportame|teletrasportame|vuelve|regresa) (?:ahi|alli)(?: por favor| plis)?")) {
            return new GameActionRequest(Kind.RETURN_THERE, "", Counterpart.NONE, true, Icon.POINT);
        }

        Matcher fromNether = FROM_NETHER.matcher(clean);
        if (fromNether.matches()) return marker(fromNether.group(1), Counterpart.OVERWORLD, true);

        Matcher marker = MARK.matcher(clean);
        if (!marker.matches()) return null;
        String label = stripMarkerPrefix(marker.group(1));
        Matcher target = TARGET_ONLY.matcher(label);
        if (target.matches()) return marker(stripMarkerPrefix(target.group(2)), dimension(target.group(1)), false);
        if (UNRECOGNIZED_TARGET.matcher(label).find()) {
            throw new IllegalArgumentException("Indica el Overworld o el Nether y el nombre del marcador.");
        }
        Matcher equivalent = EQUIVALENT.matcher(label);
        if (!equivalent.find()) return marker(label, Counterpart.NONE, true);
        return marker(label.substring(0, equivalent.start()), dimension(equivalent.group(1)), true);
    }

    private static String stripMarkerPrefix(String name) {
        return name == null ? "" : PREFIX.matcher(name).replaceFirst("").strip();
    }

    private static Counterpart dimension(String name) {
        return name.equalsIgnoreCase("nether") ? Counterpart.NETHER : Counterpart.OVERWORLD;
    }

    private static GameActionRequest marker(String name, Counterpart counterpart, boolean includeOrigin) {
        String label = name == null ? "" : name.strip();
        Matcher explicitIcon = ICON.matcher(label);
        Icon icon;
        if (explicitIcon.find()) {
            icon = switch (RecipeBook.normalize(explicitIcon.group(1))) {
                case "arbol" -> Icon.TREE;
                case "tridente" -> Icon.TRIDENT;
                case "aviso" -> Icon.CAUTION;
                case "punto" -> Icon.POINT;
                default -> throw new IllegalArgumentException("Elige un icono de árbol, tridente, aviso o punto.");
            };
            label = label.substring(0, explicitIcon.start()).strip();
        } else {
            String plain = RecipeBook.normalize(label);
            icon = plain.contains("tridente") ? Icon.TRIDENT
                    : plain.contains("bioma") || plain.contains("arbol") ? Icon.TREE
                    : plain.contains("chunk cortado") ? Icon.CAUTION : Icon.POINT;
        }
        if (label.length() >= 2 && ((label.startsWith("\"") && label.endsWith("\""))
                || (label.startsWith("«") && label.endsWith("»")))) {
            label = label.substring(1, label.length() - 1).strip();
        }
        if (label.isBlank()) throw new IllegalArgumentException("Indica un nombre, por ejemplo marca aquí como Mirador.");
        if (!validLabel(label)) throw new IllegalArgumentException("Usa un nombre de hasta 80 caracteres con letras, números y puntuación sencilla.");
        return new GameActionRequest(Kind.MARKER, label, counterpart, includeOrigin, icon);
    }

    static boolean validLabel(String label) {
        return label != null && !label.isBlank() && LABEL.matcher(label).matches();
    }
}
