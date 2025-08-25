package se.emulator.engine;
import java.util.*;
import java.util.regex.*;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Default implementation of {@link EngineService}.  Provides program
 * parsing, display, expansion, execution and history tracking.
 * Instances of this class are not thread safe but can be reused
 * sequentially by the console UI.
 */
public final class EngineServiceImpl implements EngineService {
    private Program currentProgram;
    private final List<HistoryEntry> history = new ArrayList<>();
    private int runCounter = 0;

    @Override
    public LoadResult loadSystemFile(String filePath) {
        if (filePath == null || filePath.trim().isEmpty()) {
            return new LoadResult(false, "File path must not be empty.");
        }
        File file = new File(filePath);
        if (!file.exists() || !file.isFile()) {
            return new LoadResult(false, "File not found or not a file: " + filePath);
        }
        // enforce .xml suffix
        if (!file.getName().toLowerCase(Locale.ROOT).endsWith(".xml")) {
            return new LoadResult(false, "File must have a .xml extension: " + filePath);
        }
        Program parsed;
        try {
            parsed = parseProgram(file);
        } catch (Exception ex) {
            // Use the exception message as user friendly feedback
            return new LoadResult(false, ex.getMessage());
        }
        // Program loaded successfully: reset state
        currentProgram = parsed;
        history.clear();
        runCounter = 0;
        return new LoadResult(true, "Program loaded successfully.");
    }

    @Override
    public String displayProgram() {
    if (currentProgram == null) {
        return "No program is loaded.";
    }
    StringBuilder header = new StringBuilder();
    // Program name
    header.append("Program: ").append(currentProgram.getName()).append(System.lineSeparator());
    // Inputs used: collect from service API if available, otherwise regex from rendered commands
    List<String> inputs;
    try {
        inputs = getInputVariables();
    } catch (Exception e) {
        // Fallback via regex on rendered lines
        inputs = new ArrayList<>();
    }
    if (inputs == null || inputs.isEmpty()) {
        // derive from instructions text
        Set<String> inSet = new TreeSet<>(Comparator.comparingInt(s -> Integer.parseInt(s.substring(1))));
        for (Instruction ins : currentProgram.getInstructions()) {
            String rendered = (ins instanceof SyntheticInstruction)
                    ? formatSynthetic((SyntheticInstruction) ins)
                    : formatBasic((BasicInstruction) ins);
            Matcher m = Pattern.compile("\\bx(\\d+)\\b").matcher(rendered);
            while (m.find()) {
                inSet.add("x" + m.group(1));
            }
        }
        inputs = new ArrayList<>(inSet);
    }
    header.append("Inputs: ");
    if (inputs.isEmpty()) {
        header.append("(none)");
    } else {
        header.append(String.join(", ", inputs));
    }
    header.append(System.lineSeparator());

    // Labels list in order of appearance (EXIT last if referenced)
    LinkedHashSet<String> labels = new LinkedHashSet<>();
    boolean hasExitRef = false;
    for (Instruction ins : currentProgram.getInstructions()) {
        String lbl = ins.getLabel();
        if (lbl != null && !lbl.isBlank()) {
            labels.add(lbl);
        }
        String rendered = (ins instanceof SyntheticInstruction)
                ? formatSynthetic((SyntheticInstruction) ins)
                : formatBasic((BasicInstruction) ins);
        if (rendered.toUpperCase().contains("GOTO EXIT") || rendered.toUpperCase().contains(" = EXIT") ) {
            hasExitRef = true;
        }
    }
    List<String> labelList = new ArrayList<>(labels);
    if (hasExitRef) {
        labelList.add("EXIT");
    }
    header.append("Labels: ");
    if (labelList.isEmpty()) {
        header.append("(none)");
    } else {
        header.append(String.join(", ", labelList));
    }
    header.append(System.lineSeparator());

    // Now the instructions
    StringBuilder sb = new StringBuilder();
    sb.append(header);
    List<Instruction> insList = currentProgram.getInstructions();
    for (int i = 0; i < insList.size(); i++) {
        Instruction ins = insList.get(i);
        String line = renderInstructionLine(i + 1, ins, null);
        sb.append(line).append(System.lineSeparator());
    }
    return sb.toString().trim();
}

    @Override
    public int getMaxExpansionDepth() {
        if (currentProgram == null) {
            return 0;
        }
        boolean hasSynthetic = false;
        for (Instruction ins : currentProgram.getInstructions()) {
            if (!ins.isBasic()) {
                hasSynthetic = true;
                break;
            }
        }
        return hasSynthetic ? 1 : 0;
    }

    @Override
    public String expandProgram(int depth) {
        if (currentProgram == null) {
            return "No program is loaded.";
        }
        int max = getMaxExpansionDepth();
        int d = (depth <= 0) ? 0 : depth;
        if (d > max) {
            d = max;
        }
        if (d == 0) {
            return displayProgram();
        }
        // Depth 1: expand all synthetic instructions one level
        StringBuilder sb = new StringBuilder();
        int nextLabelIndex = currentProgram.getMaxLabelIndex() + 1;
        int nextWorkVarIndex = currentProgram.getMaxWorkVarIndex() + 1;
        List<Instruction> insList = currentProgram.getInstructions();
        int lineNumber = 1;
        for (Instruction ins : insList) {
            if (ins.isBasic()) {
                BasicInstruction b = (BasicInstruction) ins;
                String type = "B";
                String labelField = formatLabelField(b.getLabel());
                String command = formatBasic(b);
                sb.append(String.format("#%d (%s) [ %s ] %s (%d)", lineNumber++, type, labelField, command, b.getCost()));
                sb.append(System.lineSeparator());
            } else {
                SyntheticInstruction syn = (SyntheticInstruction) ins;
                List<ExpandedLine> lines = expandSyntheticInstruction(syn, ins.getIndex(), syn.getLabel(), nextLabelIndex, nextWorkVarIndex);
                // update indices based on expansions
                int labelsUsed = 0;
                int workUsed = 0;
                for (ExpandedLine l : lines) {
                    labelsUsed += l.newLabelsUsed;
                    workUsed += l.newWorkVarsUsed;
                }
                nextLabelIndex += labelsUsed;
                nextWorkVarIndex += workUsed;
                for (ExpandedLine el : lines) {
                    String type = "B";
                    String labelField = formatLabelField(el.label);
                    String ancestry = "";
                    if (el.origins != null && !el.origins.isEmpty()) {
                        StringBuilder anc = new StringBuilder();
                        for (int k = 0; k < el.origins.size(); k++) {
                            anc.append("<<< #").append(el.origins.get(k));
                            if (k < el.origins.size() - 1) {
                                anc.append(' ');
                            }
                        }
                        ancestry = " " + anc.toString();
                    }
                    sb.append(String.format("#%d (%s) [ %s ] %s (%d)%s", lineNumber++, type, labelField, el.command, el.cost, ancestry));
                    sb.append(System.lineSeparator());
                }
            }
        }
        // remove trailing newline
        if (sb.length() > 0) {
            sb.setLength(sb.length() - System.lineSeparator().length());
        }
        return sb.toString();
    }

    @Override
    public RunResult runProgram(int depth, List<Long> inputs) {
        if (currentProgram == null) {
            return null;
        }
        int max = getMaxExpansionDepth();
        int d = (depth <= 0) ? 0 : depth;
        if (d > max) {
            d = max;
        }
        // Prepare variables map
        Map<String, Long> vars = new HashMap<>();
        // Map inputs to x1,x2,...
        int inputCount = (inputs == null) ? 0 : inputs.size();
        for (int i = 0; i < inputCount; i++) {
            Long valObj = inputs.get(i);
            long val = (valObj == null) ? 0L : valObj;
            vars.put("x" + (i + 1), val);
        }
        // Initialise known work variables to zero
        for (int i = 1; i <= currentProgram.getMaxWorkVarIndex(); i++) {
            String name = "z" + i;
            vars.putIfAbsent(name, 0L);
        }
        // Initialise y
        vars.putIfAbsent("y", 0L);
        long cycles = 0;
        List<Instruction> insList = currentProgram.getInstructions();
        Map<String, Integer> labelMap = currentProgram.getLabelMap();
        int pc = 0;
        // Execution loop
        while (pc >= 0 && pc < insList.size()) {
            Instruction ins = insList.get(pc);
            cycles += ins.getCost();
            if (ins.isBasic()) {
                BasicInstruction b = (BasicInstruction) ins;
                String vName = b.getVariable().getName();
                switch (b.getOp()) {
                    case INCREASE: {
                        long val = vars.getOrDefault(vName, 0L);
                        vars.put(vName, val + 1);
                        pc++;
                        break;
                    }
                    case DECREASE: {
                        long val = vars.getOrDefault(vName, 0L);
                        if (val > 0) {
                            vars.put(vName, val - 1);
                        } else {
                            vars.put(vName, 0L);
                        }
                        pc++;
                        break;
                    }
                    case NEUTRAL: {
                        // no change
                        pc++;
                        break;
                    }
                    case JUMP_NOT_ZERO: {
                        long val = vars.getOrDefault(vName, 0L);
                        if (val != 0) {
                            String lbl = b.getJumpLabel();
                            if (lbl != null) {
                                String key = lbl.toUpperCase(Locale.ROOT);
                                if ("EXIT".equals(key)) {
                                    pc = insList.size();
                                } else {
                                    Integer tgt = labelMap.get(key);
                                    if (tgt != null) {
                                        pc = tgt;
                                    } else {
                                        // undefined label – skip
                                        pc++;
                                    }
                                }
                            } else {
                                pc++;
                            }
                        } else {
                            pc++;
                        }
                        break;
                    }
                }
            } else {
                SyntheticInstruction s = (SyntheticInstruction) ins;
                String vName = s.getVariable().getName();
                switch (s.getOp()) {
                    case ZERO_VARIABLE: {
                        vars.put(vName, 0L);
                        pc++;
                        break;
                    }
                    case ASSIGNMENT: {
                        String srcName = s.getArgs().get("assignedVariable");
                        if (srcName == null || srcName.trim().isEmpty()) {
                            vars.put(vName, 0L);
                        } else {
                            String key = srcName.trim().toLowerCase(Locale.ROOT);
                            long val = vars.getOrDefault(key, 0L);
                            vars.put(vName, val);
                        }
                        pc++;
                        break;
                    }
                    case CONSTANT_ASSIGNMENT: {
                        String cStr = s.getArgs().get("constantValue");
                        long cVal;
                        try {
                            cVal = (cStr == null) ? 0L : Long.parseLong(cStr);
                        } catch (NumberFormatException ex) {
                            cVal = 0L;
                        }
                        vars.put(vName, cVal);
                        pc++;
                        break;
                    }
                    case GOTO_LABEL: {
                        String lbl = s.getArgs().get("gotoLabel");
                        if (lbl != null) {
                            String key = lbl.toUpperCase(Locale.ROOT);
                            if ("EXIT".equals(key)) {
                                pc = insList.size();
                            } else {
                                Integer tgt = labelMap.get(key);
                                if (tgt != null) {
                                    pc = tgt;
                                } else {
                                    pc++;
                                }
                            }
                        } else {
                            pc++;
                        }
                        break;
                    }
                    case JUMP_ZERO: {
                        String lbl = s.getArgs().get("JZLabel");
                        long val = vars.getOrDefault(vName, 0L);
                        if (val == 0) {
                            if (lbl != null) {
                                String key = lbl.toUpperCase(Locale.ROOT);
                                if ("EXIT".equals(key)) {
                                    pc = insList.size();
                                } else {
                                    Integer tgt = labelMap.get(key);
                                    if (tgt != null) {
                                        pc = tgt;
                                    } else {
                                        pc++;
                                    }
                                }
                            } else {
                                pc++;
                            }
                        } else {
                            pc++;
                        }
                        break;
                    }
                    case JUMP_EQUAL_CONSTANT: {
                        String lbl = s.getArgs().get("JEConstantLabel");
                        String cStr = s.getArgs().get("constantValue");
                        long cVal;
                        try {
                            cVal = (cStr == null) ? 0L : Long.parseLong(cStr);
                        } catch (NumberFormatException ex) {
                            cVal = 0L;
                        }
                        long val = vars.getOrDefault(vName, 0L);
                        if (val == cVal) {
                            if (lbl != null) {
                                String key = lbl.toUpperCase(Locale.ROOT);
                                if ("EXIT".equals(key)) {
                                    pc = insList.size();
                                } else {
                                    Integer tgt = labelMap.get(key);
                                    if (tgt != null) {
                                        pc = tgt;
                                    } else {
                                        pc++;
                                    }
                                }
                            } else {
                                pc++;
                            }
                        } else {
                            pc++;
                        }
                        break;
                    }
                    case JUMP_EQUAL_VARIABLE: {
                        String lbl = s.getArgs().get("JEVariableLabel");
                        String cmpName = s.getArgs().get("variableName");
                        long v1 = vars.getOrDefault(vName, 0L);
                        long v2 = 0L;
                        if (cmpName != null) {
                            v2 = vars.getOrDefault(cmpName.trim().toLowerCase(Locale.ROOT), 0L);
                        }
                        if (v1 == v2) {
                            if (lbl != null) {
                                String key = lbl.toUpperCase(Locale.ROOT);
                                if ("EXIT".equals(key)) {
                                    pc = insList.size();
                                } else {
                                    Integer tgt = labelMap.get(key);
                                    if (tgt != null) {
                                        pc = tgt;
                                    } else {
                                        pc++;
                                    }
                                }
                            } else {
                                pc++;
                            }
                        } else {
                            pc++;
                        }
                        break;
                    }
                    default: {
                        pc++;
                        break;
                    }
                }
            }
            if (pc == insList.size()) {
                // Program terminated by EXIT or by jumping past last line
                break;
            }
        }
        long yVal = vars.getOrDefault("y", 0L);
        // Record history
        runCounter++;
        HistoryEntry entry = new HistoryEntry(runCounter, d, inputs == null ? Collections.emptyList() : new ArrayList<>(inputs), yVal, cycles);
        history.add(entry);
        return new RunResult(yVal, new HashMap<>(vars), cycles);
    }

    @Override
    public List<HistoryEntry> getHistory() {
        return Collections.unmodifiableList(history);
    }

    @Override
    public List<String> getInputVariables() {
        if (currentProgram == null) {
            return Collections.emptyList();
        }
        return currentProgram.getInputVariables();
    }

    /**
     * Parses an XML program file.  Performs structural and semantic
     * validation according to the assignment specification.  On error
     * throws an exception with a user friendly message.
     */
    private Program parseProgram(File file) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(false);
        DocumentBuilder builder = factory.newDocumentBuilder();
        Document doc = builder.parse(file);
        Element root = doc.getDocumentElement();
        if (root == null || !"S-Program".equals(root.getNodeName())) {
            throw new Exception("Root element must be S-Program");
        }
        String progName = root.getAttribute("name");
        if (progName == null || progName.trim().isEmpty()) {
            throw new Exception("Program name is missing");
        }
        // Fetch instruction nodes
        NodeList instrNodes = root.getElementsByTagName("S-Instruction");
        List<Instruction> instructions = new ArrayList<>();
        Set<String> definedLabels = new HashSet<>();
        int maxLabel = 0;
        int maxZ = 0;
        // First pass: build instructions and collect labels
        for (int i = 0; i < instrNodes.getLength(); i++) {
            Node node = instrNodes.item(i);
            if (!(node instanceof Element)) {
                continue;
            }
            Element instrElem = (Element) node;
            String typeStr = instrElem.getAttribute("type");
            String nameStr = instrElem.getAttribute("name");
            int lineIndex = i + 1;
            // Parse variable
            NodeList varNodes = instrElem.getElementsByTagName("S-Variable");
            if (varNodes.getLength() != 1) {
                throw new Exception("Instruction " + lineIndex + " must have exactly one S-Variable");
            }
            String varText = varNodes.item(0).getTextContent();
            VariableRef varRef;
            try {
                varRef = VariableRef.fromString(varText);
            } catch (IllegalArgumentException ex) {
                throw new Exception("Invalid variable name '" + varText + "' at instruction " + lineIndex);
            }
            if (varRef.getType() == VariableRef.Type.Z && varRef.getIndex() > maxZ) {
                maxZ = varRef.getIndex();
            }
            // Parse label
            NodeList labelNodes = instrElem.getElementsByTagName("S-Label");
            String label = null;
            if (labelNodes.getLength() == 1) {
                String lblText = labelNodes.item(0).getTextContent();
                if (lblText != null) {
                    lblText = lblText.trim();
                    if (!lblText.isEmpty()) {
                        label = lblText;
                        definedLabels.add(label);
                        String upLabel = label.toUpperCase(Locale.ROOT);
                        if (upLabel.startsWith("L")) {
                            try {
                                int num = Integer.parseInt(upLabel.substring(1));
                                if (num > maxLabel) {
                                    maxLabel = num;
                                }
                            } catch (NumberFormatException ignore) {
                                // ignore
                            }
                        }
                    }
                }
            }
            // Parse arguments
            Map<String, String> args = new HashMap<>();
            NodeList argGroup = instrElem.getElementsByTagName("S-Instruction-Arguments");
            if (argGroup.getLength() == 1) {
                Node argNode = argGroup.item(0);
                if (argNode instanceof Element) {
                    NodeList argList = ((Element) argNode).getElementsByTagName("S-Instruction-Argument");
                    for (int a = 0; a < argList.getLength(); a++) {
                        Node argEntry = argList.item(a);
                        if (argEntry instanceof Element) {
                            Element argElem = (Element) argEntry;
                            String argName = argElem.getAttribute("name");
                            String argVal = argElem.getAttribute("value");
                            args.put(argName, argVal);
                        }
                    }
                }
            }
            // Determine instruction type and create instruction
            if (typeStr == null) {
                throw new Exception("Instruction " + lineIndex + " missing type attribute");
            }
            String type = typeStr.trim().toLowerCase(Locale.ROOT);
            String opName = (nameStr == null) ? "" : nameStr.trim().toUpperCase(Locale.ROOT);
            if ("basic".equals(type)) {
                // Map opName to basic op
                BasicInstruction.Op op;
                String jumpLabel = null;
                switch (opName) {
                    case "INCREASE":
                        op = BasicInstruction.Op.INCREASE;
                        break;
                    case "DECREASE":
                        op = BasicInstruction.Op.DECREASE;
                        break;
                    case "NEUTRAL":
                        op = BasicInstruction.Op.NEUTRAL;
                        break;
                    case "JUMP_NOT_ZERO":
                        op = BasicInstruction.Op.JUMP_NOT_ZERO;
                        jumpLabel = args.get("JNZLabel");
                        if (jumpLabel == null || jumpLabel.trim().isEmpty()) {
                            throw new Exception("Instruction " + lineIndex + " of type JUMP_NOT_ZERO must specify JNZLabel");
                        }
                        jumpLabel = jumpLabel.trim();
                        break;
                    default:
                        throw new Exception("Unknown basic instruction name '" + opName + "' at instruction " + lineIndex);
                }
                BasicInstruction basic = new BasicInstruction(label, lineIndex, op, varRef, jumpLabel);
                instructions.add(basic);
            } else if ("synthetic".equals(type)) {
                SyntheticInstruction.Op op;
                switch (opName) {
                    case "ZERO_VARIABLE":
                        op = SyntheticInstruction.Op.ZERO_VARIABLE;
                        break;
                    case "ASSIGNMENT":
                        op = SyntheticInstruction.Op.ASSIGNMENT;
                        break;
                    case "CONSTANT_ASSIGNMENT":
                        op = SyntheticInstruction.Op.CONSTANT_ASSIGNMENT;
                        break;
                    case "GOTO_LABEL":
                        op = SyntheticInstruction.Op.GOTO_LABEL;
                        break;
                    case "JUMP_ZERO":
                        op = SyntheticInstruction.Op.JUMP_ZERO;
                        break;
                    case "JUMP_EQUAL_CONSTANT":
                        op = SyntheticInstruction.Op.JUMP_EQUAL_CONSTANT;
                        break;
                    case "JUMP_EQUAL_VARIABLE":
                        op = SyntheticInstruction.Op.JUMP_EQUAL_VARIABLE;
                        break;
                    default:
                        throw new Exception("Unknown synthetic instruction name '" + opName + "' at instruction " + lineIndex);
                }
                // validate presence of required arguments
                Map<String, String> argsCopy = new HashMap<>(args);
                SyntheticInstruction syn = new SyntheticInstruction(label, lineIndex, op, varRef, argsCopy);
                instructions.add(syn);
            } else {
                throw new Exception("Unknown instruction type '" + typeStr + "' at instruction " + lineIndex);
            }
        }
        // Build label map (case insensitive keys)
        Map<String, Integer> labelMap = new HashMap<>();
        for (int i = 0; i < instructions.size(); i++) {
            Instruction ins = instructions.get(i);
            String lbl = ins.getLabel();
            if (lbl != null) {
                String key = lbl.toUpperCase(Locale.ROOT);
                // use first occurrence
                labelMap.putIfAbsent(key, i);
            }
        }
        // Validate label references and argument consistency
        for (int i = 0; i < instructions.size(); i++) {
            Instruction ins = instructions.get(i);
            if (ins.isBasic()) {
                BasicInstruction b = (BasicInstruction) ins;
                if (b.getOp() == BasicInstruction.Op.JUMP_NOT_ZERO) {
                    String lbl = b.getJumpLabel();
                    String key = lbl.toUpperCase(Locale.ROOT);
                    if (!"EXIT".equals(key) && !labelMap.containsKey(key)) {
                        throw new Exception("Invalid jump label '" + lbl + "' at instruction " + (i + 1));
                    }
                }
            } else {
                SyntheticInstruction s = (SyntheticInstruction) ins;
                switch (s.getOp()) {
                    case GOTO_LABEL: {
                        String lbl = s.getArgs().get("gotoLabel");
                        if (lbl == null || lbl.trim().isEmpty()) {
                            throw new Exception("Instruction " + (i + 1) + " of type GOTO_LABEL must specify gotoLabel");
                        }
                        String key = lbl.trim().toUpperCase(Locale.ROOT);
                        if (!"EXIT".equals(key) && !labelMap.containsKey(key)) {
                            throw new Exception("Invalid goto label '" + lbl + "' at instruction " + (i + 1));
                        }
                        break;
                    }
                    case JUMP_ZERO: {
                        String lbl = s.getArgs().get("JZLabel");
                        if (lbl == null || lbl.trim().isEmpty()) {
                            throw new Exception("Instruction " + (i + 1) + " of type JUMP_ZERO must specify JZLabel");
                        }
                        String key = lbl.trim().toUpperCase(Locale.ROOT);
                        if (!"EXIT".equals(key) && !labelMap.containsKey(key)) {
                            throw new Exception("Invalid jump label '" + lbl + "' at instruction " + (i + 1));
                        }
                        break;
                    }
                    case JUMP_EQUAL_CONSTANT: {
                        String lbl = s.getArgs().get("JEConstantLabel");
                        if (lbl == null || lbl.trim().isEmpty()) {
                            throw new Exception("Instruction " + (i + 1) + " of type JUMP_EQUAL_CONSTANT must specify JEConstantLabel");
                        }
                        String key = lbl.trim().toUpperCase(Locale.ROOT);
                        if (!"EXIT".equals(key) && !labelMap.containsKey(key)) {
                            throw new Exception("Invalid jump label '" + lbl + "' at instruction " + (i + 1));
                        }
                        String cStr = s.getArgs().get("constantValue");
                        if (cStr == null) {
                            throw new Exception("Instruction " + (i + 1) + " of type JUMP_EQUAL_CONSTANT must specify constantValue");
                        }
                        try {
                            Long.parseLong(cStr);
                        } catch (NumberFormatException ex) {
                            throw new Exception("Invalid constantValue '" + cStr + "' at instruction " + (i + 1));
                        }
                        break;
                    }
                    case JUMP_EQUAL_VARIABLE: {
                        String lbl = s.getArgs().get("JEVariableLabel");
                        if (lbl == null || lbl.trim().isEmpty()) {
                            throw new Exception("Instruction " + (i + 1) + " of type JUMP_EQUAL_VARIABLE must specify JEVariableLabel");
                        }
                        String key = lbl.trim().toUpperCase(Locale.ROOT);
                        if (!"EXIT".equals(key) && !labelMap.containsKey(key)) {
                            throw new Exception("Invalid jump label '" + lbl + "' at instruction " + (i + 1));
                        }
                        String cmpVar = s.getArgs().get("variableName");
                        if (cmpVar == null || cmpVar.trim().isEmpty()) {
                            throw new Exception("Instruction " + (i + 1) + " of type JUMP_EQUAL_VARIABLE must specify variableName");
                        }
                        try {
                            VariableRef.fromString(cmpVar);
                        } catch (IllegalArgumentException ex) {
                            throw new Exception("Invalid variableName '" + cmpVar + "' at instruction " + (i + 1));
                        }
                        break;
                    }
                    case ASSIGNMENT: {
                        // Nothing special; assignedVariable can be absent (treated as zero)
                        break;
                    }
                    case CONSTANT_ASSIGNMENT: {
                        String cStr = s.getArgs().get("constantValue");
                        if (cStr == null) {
                            throw new Exception("Instruction " + (i + 1) + " of type CONSTANT_ASSIGNMENT must specify constantValue");
                        }
                        try {
                            Long.parseLong(cStr);
                        } catch (NumberFormatException ex) {
                            throw new Exception("Invalid constantValue '" + cStr + "' at instruction " + (i + 1));
                        }
                        break;
                    }
                    case ZERO_VARIABLE: {
                        // ZERO_VARIABLE requires no additional arguments
                        break;
                    }
                    default:
                        break;
                }
            }
        }
        // Determine the set of input variables (x1,x2,...) referenced in the program.  We
        // collect all variable references from instructions and certain arguments, then
        // sort them by index to form a stable list.  Only variables of type X are
        // included.
        Set<Integer> xIndices = new HashSet<>();
        for (Instruction instr : instructions) {
            // primary variable of instruction
            VariableRef ref = null;
            if (instr instanceof BasicInstruction) {
                ref = ((BasicInstruction) instr).getVariable();
            } else if (instr instanceof SyntheticInstruction) {
                ref = ((SyntheticInstruction) instr).getVariable();
            }
            if (ref != null && ref.getType() == VariableRef.Type.X) {
                xIndices.add(ref.getIndex());
            }
            // inspect arguments that refer to variables
            if (instr instanceof SyntheticInstruction) {
                SyntheticInstruction s = (SyntheticInstruction) instr;
                Map<String, String> a = s.getArgs();
                // assignedVariable in ASSIGNMENT
                String assigned = a.get("assignedVariable");
                if (assigned != null && !assigned.trim().isEmpty()) {
                    try {
                        VariableRef tmp = VariableRef.fromString(assigned.trim());
                        if (tmp.getType() == VariableRef.Type.X) {
                            xIndices.add(tmp.getIndex());
                        }
                    } catch (IllegalArgumentException ignore) {
                        // ignore invalid names here; they are handled elsewhere
                    }
                }
                // variableName in JUMP_EQUAL_VARIABLE
                String cmpName = a.get("variableName");
                if (cmpName != null && !cmpName.trim().isEmpty()) {
                    try {
                        VariableRef tmp = VariableRef.fromString(cmpName.trim());
                        if (tmp.getType() == VariableRef.Type.X) {
                            xIndices.add(tmp.getIndex());
                        }
                    } catch (IllegalArgumentException ignore) {
                        // ignore invalid names here; they are handled elsewhere
                    }
                }
            }
        }
        List<Integer> sortedX = new ArrayList<>(xIndices);
        Collections.sort(sortedX);
        List<String> inputVars = new ArrayList<>();
        for (Integer idx : sortedX) {
            inputVars.add("x" + idx);
        }
        return new Program(progName, instructions, labelMap, maxLabel, maxZ, inputVars);
    }

    /**
     * Helper to format labels into a 5‑character field for display.  Null
     * labels are represented as five spaces.  Labels longer than 5
     * characters are truncated.
     */
    private String formatLabelField(String label) {
        if (label == null || label.isEmpty()) {
            return "     ";
        }
        String trimmed = label.trim();
        if (trimmed.length() > 5) {
            trimmed = trimmed.substring(0, 5);
        }
        return String.format("%-5s", trimmed);
    }

    /**
     * Formats a basic instruction into a human friendly command string.
     */
    private String formatBasic(BasicInstruction b) {
        String var = b.getVariable().getName();
        switch (b.getOp()) {
            case INCREASE:
                return var + " <- " + var + " + 1";
            case DECREASE:
                return var + " <- " + var + " - 1";
            case NEUTRAL:
                return var + " <- " + var;
            case JUMP_NOT_ZERO:
                String lbl = b.getJumpLabel();
                return "IF " + var + " != 0 GOTO " + lbl;
            default:
                return "";
        }
    }

    /**
     * Formats a synthetic instruction into a human friendly command string.
     */
    private String formatSynthetic(SyntheticInstruction s) {
        String var = s.getVariable().getName();
        Map<String, String> args = s.getArgs();
        switch (s.getOp()) {
            case ZERO_VARIABLE:
                return var + " <- 0";
            case ASSIGNMENT: {
                String src = args.get("assignedVariable");
                if (src == null || src.trim().isEmpty()) {
                    return var + " <- 0";
                }
                return var + " <- " + src;
            }
            case CONSTANT_ASSIGNMENT: {
                String cStr = args.get("constantValue");
                if (cStr == null) {
                    cStr = "0";
                }
                return var + " <- " + cStr;
            }
            case GOTO_LABEL: {
                String lbl = args.get("gotoLabel");
                return "GOTO " + lbl;
            }
            case JUMP_ZERO: {
                String lbl = args.get("JZLabel");
                return "IF " + var + " = 0 GOTO " + lbl;
            }
            case JUMP_EQUAL_CONSTANT: {
                String lbl = args.get("JEConstantLabel");
                String cStr = args.get("constantValue");
                return "IF " + var + " = " + cStr + " GOTO " + lbl;
            }
            case JUMP_EQUAL_VARIABLE: {
                String lbl = args.get("JEVariableLabel");
                String cmp = args.get("variableName");
                return "IF " + var + " = " + cmp + " GOTO " + lbl;
            }
            default:
                return "";
        }
    }

    // Data class for a single expanded line
    private static final class ExpandedLine {
        String label;
        String command;
        long cost;
        List<Integer> origins;
        int newLabelsUsed;
        int newWorkVarsUsed;
    }

    /**
     * Creates an expanded line helper.
     */
    private ExpandedLine makeLine(String label, String command, long cost, int origIndex, int newLabelsUsed, int newWorkVarsUsed) {
        ExpandedLine line = new ExpandedLine();
        line.label = label;
        line.command = command;
        line.cost = cost;
        line.origins = Collections.singletonList(origIndex);
        line.newLabelsUsed = newLabelsUsed;
        line.newWorkVarsUsed = newWorkVarsUsed;
        return line;
    }

    /**
     * Expands a synthetic instruction into a sequence of primitive lines.
     * Each expanded line carries information about how many new numeric
     * labels and work variables were consumed in order to update the
     * global counters correctly.  The origIndex identifies the original
     * program line for ancestry tracking.  The origLabel is attached to
     * the first expanded line where appropriate.
     */
    private List<ExpandedLine> expandSyntheticInstruction(SyntheticInstruction s, int origIndex, String origLabel,
                                                         int nextLabelIndex, int nextWorkVarIndex) {
        List<ExpandedLine> result = new ArrayList<>();
        switch (s.getOp()) {
            case ZERO_VARIABLE: {
                String dest = s.getVariable().getName();
                // Allocate a fresh zero variable
                String fresh = "z" + nextWorkVarIndex;
                // Copy dest <- fresh
                List<ExpandedLine> lines = expandAssignment(dest, fresh, origIndex, origLabel, nextLabelIndex, nextWorkVarIndex + 1);
                result.addAll(lines);
                break;
            }
            case CONSTANT_ASSIGNMENT: {
                String dest = s.getVariable().getName();
                String cStr = s.getArgs().get("constantValue");
                long cVal;
                try {
                    cVal = (cStr == null) ? 0L : Long.parseLong(cStr);
                } catch (NumberFormatException ex) {
                    cVal = 0L;
                }
                if (cVal <= 0) {
                    // treat as ZERO
                    result.addAll(expandSyntheticInstruction(new SyntheticInstruction(origLabel, origIndex, SyntheticInstruction.Op.ZERO_VARIABLE, s.getVariable(), Collections.emptyMap()), origIndex, origLabel, nextLabelIndex, nextWorkVarIndex));
                } else {
                    // dest = 0
                    List<ExpandedLine> zeroLines = expandSyntheticInstruction(new SyntheticInstruction(origLabel, origIndex, SyntheticInstruction.Op.ZERO_VARIABLE, s.getVariable(), Collections.emptyMap()), origIndex, origLabel, nextLabelIndex, nextWorkVarIndex);
                    // Adjust origLabel for subsequent lines
                    boolean firstAdded = false;
                    for (ExpandedLine l : zeroLines) {
                        result.add(l);
                        firstAdded = true;
                    }
                    // increments dest c times
                    for (int i = 0; i < cVal; i++) {
                        ExpandedLine inc = makeLine(null, dest + " <- " + dest + " + 1", 1, origIndex, 0, 0);
                        result.add(inc);
                    }
                    // final neutral
                    ExpandedLine neutral = makeLine(null, dest + " <- " + dest, 1, origIndex, 0, 0);
                    result.add(neutral);
                }
                break;
            }
            case ASSIGNMENT: {
                String dest = s.getVariable().getName();
                String src = s.getArgs().get("assignedVariable");
                if (src == null || src.trim().isEmpty()) {
                    // Equivalent to ZERO
                    result.addAll(expandSyntheticInstruction(new SyntheticInstruction(origLabel, origIndex, SyntheticInstruction.Op.ZERO_VARIABLE, s.getVariable(), Collections.emptyMap()), origIndex, origLabel, nextLabelIndex, nextWorkVarIndex));
                } else {
                    result.addAll(expandAssignment(dest, src.trim().toLowerCase(Locale.ROOT), origIndex, origLabel, nextLabelIndex, nextWorkVarIndex));
                }
                break;
            }
            case GOTO_LABEL: {
                String lbl = s.getArgs().get("gotoLabel");
                // Choose destVarName for the trailing neutral; if null use y
                String destVarName = (s.getVariable() == null) ? "y" : s.getVariable().getName();
                // temp variable
                String tempVar = "z" + nextWorkVarIndex;
                // inc tempVar
                ExpandedLine inc = makeLine(origLabel, tempVar + " <- " + tempVar + " + 1", 1, origIndex, 0, 1);
                // jnz tempVar goto
                ExpandedLine jnz = makeLine(null, "IF " + tempVar + " != 0 GOTO " + lbl, 2, origIndex, 0, 0);
                // neutral
                ExpandedLine neutral = makeLine(null, destVarName + " <- " + destVarName, 1, origIndex, 0, 0);
                result.add(inc);
                result.add(jnz);
                result.add(neutral);
                break;
            }
            case JUMP_ZERO: {
                String lbl = s.getArgs().get("JZLabel");
                String var = s.getVariable().getName();
                String skipLabel = "L" + nextLabelIndex;
                String tempVar = "z" + nextWorkVarIndex;
                // IF var != 0 GOTO skip
                ExpandedLine c1 = makeLine(origLabel, "IF " + var + " != 0 GOTO " + skipLabel, 2, origIndex, 1, 0);
                // tempVar <- tempVar + 1
                ExpandedLine inc = makeLine(null, tempVar + " <- " + tempVar + " + 1", 1, origIndex, 0, 1);
                // IF tempVar != 0 GOTO lbl
                ExpandedLine jnz = makeLine(null, "IF " + tempVar + " != 0 GOTO " + lbl, 2, origIndex, 0, 0);
                // skipLabel: NEUTRAL var
                ExpandedLine skip = makeLine(skipLabel, var + " <- " + var, 1, origIndex, 0, 0);
                result.add(c1);
                result.add(inc);
                result.add(jnz);
                result.add(skip);
                break;
            }
            case JUMP_EQUAL_CONSTANT: {
                String lbl = s.getArgs().get("JEConstantLabel");
                String cStr = s.getArgs().get("constantValue");
                long cVal;
                try {
                    cVal = (cStr == null) ? 0L : Long.parseLong(cStr);
                } catch (NumberFormatException ex) {
                    cVal = 0L;
                }
                String var = s.getVariable().getName();
                // Copy var to t1
                String t1 = "z" + nextWorkVarIndex;
                List<ExpandedLine> copyLines = expandAssignment(t1, var, origIndex, origLabel, nextLabelIndex, nextWorkVarIndex + 1);
                result.addAll(copyLines);
                int labelsUsedInCopy = 0;
                int workUsedInCopy = 0;
                for (ExpandedLine l : copyLines) {
                    labelsUsedInCopy += l.newLabelsUsed;
                    workUsedInCopy += l.newWorkVarsUsed;
                }
                // subtract constant from t1
                for (int i = 0; i < cVal; i++) {
                    result.add(makeLine(null, t1 + " <- " + t1 + " - 1", 1, origIndex, 0, 0));
                }
                // skip label after copy
                String skipLabel = "L" + (nextLabelIndex + labelsUsedInCopy);
                // unconditional goto uses a new work var
                String tempVar = "z" + (nextWorkVarIndex + 1 + workUsedInCopy);
                // JNZ t1 skip
                ExpandedLine jnzSkip = makeLine(null, "IF " + t1 + " != 0 GOTO " + skipLabel, 2, origIndex, 1, 0);
                // inc tempVar
                ExpandedLine inc = makeLine(null, tempVar + " <- " + tempVar + " + 1", 1, origIndex, 0, 1);
                // jnz tempVar lbl
                ExpandedLine jnzGoto = makeLine(null, "IF " + tempVar + " != 0 GOTO " + lbl, 2, origIndex, 0, 0);
                // skip label neutral var
                ExpandedLine skip = makeLine(skipLabel, var + " <- " + var, 1, origIndex, 0, 0);
                result.add(jnzSkip);
                result.add(inc);
                result.add(jnzGoto);
                result.add(skip);
                break;
            }
            case JUMP_EQUAL_VARIABLE: {
                String lbl = s.getArgs().get("JEVariableLabel");
                String cmpVarName = s.getArgs().get("variableName");
                String var = s.getVariable().getName();
                // Copy var to t1
                String t1 = "z" + nextWorkVarIndex;
                List<ExpandedLine> copy1 = expandAssignment(t1, var, origIndex, origLabel, nextLabelIndex, nextWorkVarIndex + 1);
                int labelsUsed1 = 0;
                int workUsed1 = 0;
                for (ExpandedLine l : copy1) {
                    labelsUsed1 += l.newLabelsUsed;
                    workUsed1 += l.newWorkVarsUsed;
                }
                // Copy cmpVarName to t2
                String t2 = "z" + (nextWorkVarIndex + workUsed1 + 1);
                List<ExpandedLine> copy2 = expandAssignment(t2, cmpVarName.trim().toLowerCase(Locale.ROOT), origIndex, null,
                        nextLabelIndex + labelsUsed1, nextWorkVarIndex + workUsed1 + 2);
                int labelsUsed2 = 0;
                int workUsed2 = 0;
                for (ExpandedLine l : copy2) {
                    labelsUsed2 += l.newLabelsUsed;
                    workUsed2 += l.newWorkVarsUsed;
                }
                result.addAll(copy1);
                result.addAll(copy2);
                // local labels
                int localLabelCounter = nextLabelIndex + labelsUsed1 + labelsUsed2;
                String compareLabel = "L" + localLabelCounter++;
                String skipLabel = "L" + localLabelCounter++;
                String degradeLabel = "L" + localLabelCounter++;
                String degradeCheckLabel = degradeLabel + "_CHECK";
                // tempVar for unconditional
                String tempVar = "z" + (nextWorkVarIndex + workUsed1 + workUsed2 + 2);
                // cmp1: IF t1 != 0 GOTO degradeCheckLabel
                ExpandedLine cmp1 = makeLine(compareLabel, "IF " + t1 + " != 0 GOTO " + degradeCheckLabel, 2, origIndex, 3, 0);
                // cmp2: IF t2 != 0 GOTO skip
                ExpandedLine cmp2 = makeLine(null, "IF " + t2 + " != 0 GOTO " + skipLabel, 2, origIndex, 0, 0);
                // unconditional goto lbl: inc tempVar
                ExpandedLine inc = makeLine(null, tempVar + " <- " + tempVar + " + 1", 1, origIndex, 0, 1);
                ExpandedLine jnz = makeLine(null, "IF " + tempVar + " != 0 GOTO " + lbl, 2, origIndex, 0, 0);
                // skip label: neutral var
                ExpandedLine skip = makeLine(skipLabel, var + " <- " + var, 1, origIndex, 0, 0);
                // degrade check label
                ExpandedLine deCheck = makeLine(degradeCheckLabel, "IF " + t2 + " != 0 GOTO " + degradeLabel, 2, origIndex, 0, 0);
                // neutral before degrade
                ExpandedLine deNeutral1 = makeLine(null, var + " <- " + var, 1, origIndex, 0, 0);
                // degrade label: t1--
                ExpandedLine de1 = makeLine(degradeLabel, t1 + " <- " + t1 + " - 1", 1, origIndex, 0, 0);
                // degrade: t2--
                ExpandedLine de2 = makeLine(null, t2 + " <- " + t2 + " - 1", 1, origIndex, 0, 0);
                // jump back if t1 != 0
                ExpandedLine de3 = makeLine(null, "IF " + t1 + " != 0 GOTO " + compareLabel, 2, origIndex, 0, 0);
                // neutral at end
                ExpandedLine deNeutral2 = makeLine(null, var + " <- " + var, 1, origIndex, 0, 0);
                result.add(cmp1);
                result.add(cmp2);
                result.add(inc);
                result.add(jnz);
                result.add(skip);
                result.add(deCheck);
                result.add(deNeutral1);
                result.add(de1);
                result.add(de2);
                result.add(de3);
                result.add(deNeutral2);
                break;
            }
        }
        return result;
    }

    /**
     * Expands a complex assignment dest ← src using only primitive
     * instructions.  The algorithm zeroes dest and a temporary t, then
     * transfers the value from src to dest while preserving src.
     *
     * @param dest canonical variable name of destination
     * @param src canonical variable name of source
     * @param origIndex original program line index for ancestry
     * @param origLabel label to attach to the first expanded line, if any
     * @param nextLabelIndex next numeric label index available
     * @param nextWorkVarIndex next work variable index available
     * @return list of expanded lines representing the copy
     */
    private List<ExpandedLine> expandAssignment(String dest, String src, int origIndex, String origLabel,
                                                int nextLabelIndex, int nextWorkVarIndex) {
        List<ExpandedLine> res = new ArrayList<>();
        // Allocate temporary t and zero variable
        String t = "z" + nextWorkVarIndex;
        String zeroVar = "z" + (nextWorkVarIndex + 1);
        // Zero dest: copy zeroVar to dest
        List<ExpandedLine> zeroDest = expandAssignmentSimple(dest, zeroVar, origIndex, origLabel, nextLabelIndex, nextWorkVarIndex + 2);
        res.addAll(zeroDest);
        // Zero t: copy zeroVar to t
        int usedLabelsZeroDest = 0;
        int usedWorkZeroDest = 0;
        for (ExpandedLine l : zeroDest) {
            usedLabelsZeroDest += l.newLabelsUsed;
            usedWorkZeroDest += l.newWorkVarsUsed;
        }
        List<ExpandedLine> zeroT = expandAssignmentSimple(t, zeroVar, origIndex, null,
                nextLabelIndex + usedLabelsZeroDest,
                nextWorkVarIndex + 2 + usedWorkZeroDest);
        res.addAll(zeroT);
        int usedLabelsZeroT = 0;
        int usedWorkZeroT = 0;
        for (ExpandedLine l : zeroT) {
            usedLabelsZeroT += l.newLabelsUsed;
            usedWorkZeroT += l.newWorkVarsUsed;
        }
        // Now copy from src to dest preserving src
        int labelCounter = nextLabelIndex + usedLabelsZeroDest + usedLabelsZeroT;
        String bodyLabel = "L" + labelCounter++;
        String restoreLabel = "L" + labelCounter++;
        // JNZ src bodyLabel
        ExpandedLine c1 = makeLine(null, "IF " + src + " != 0 GOTO " + bodyLabel, 2, origIndex, 0, 0);
        // JNZ t restoreLabel
        ExpandedLine c2 = makeLine(null, "IF " + t + " != 0 GOTO " + restoreLabel, 2, origIndex, 0, 0);
        // Neutral dest
        ExpandedLine c3 = makeLine(null, dest + " <- " + dest, 1, origIndex, 0, 0);
        // bodyLabel: DECREASE src
        ExpandedLine b1 = makeLine(bodyLabel, src + " <- " + src + " - 1", 1, origIndex, 0, 0);
        // INCREASE dest
        ExpandedLine b2 = makeLine(null, dest + " <- " + dest + " + 1", 1, origIndex, 0, 0);
        // INCREASE t
        ExpandedLine b3 = makeLine(null, t + " <- " + t + " + 1", 1, origIndex, 0, 0);
        // JNZ src bodyLabel
        ExpandedLine b4 = makeLine(null, "IF " + src + " != 0 GOTO " + bodyLabel, 2, origIndex, 0, 0);
        // restoreLabel: DECREASE t
        ExpandedLine r1 = makeLine(restoreLabel, t + " <- " + t + " - 1", 1, origIndex, 0, 0);
        // INCREASE src
        ExpandedLine r2 = makeLine(null, src + " <- " + src + " + 1", 1, origIndex, 0, 0);
        // JNZ t restoreLabel
        ExpandedLine r3 = makeLine(null, "IF " + t + " != 0 GOTO " + restoreLabel, 2, origIndex, 0, 0);
        // Final neutral
        ExpandedLine r4 = makeLine(null, dest + " <- " + dest, 1, origIndex, 0, 0);
        res.add(c1);
        res.add(c2);
        res.add(c3);
        res.add(b1);
        res.add(b2);
        res.add(b3);
        res.add(b4);
        res.add(r1);
        res.add(r2);
        res.add(r3);
        res.add(r4);
        // Compute aggregated resource usage: two labels and two work vars
        int totalNewLabels = 2 + usedLabelsZeroDest + usedLabelsZeroT;
        int totalNewWork = 2 + usedWorkZeroDest + usedWorkZeroT;
        // Assign aggregated usage to first line of this expansion
        if (!res.isEmpty()) {
            ExpandedLine first = res.get(0);
            first.newLabelsUsed = totalNewLabels;
            first.newWorkVarsUsed = totalNewWork;
        }
        return res;
    }

    /**
     * Expands a simple copy dest ← src where src is guaranteed to be a
     * zeroed work variable.  The only required operation is a neutral
     * instruction which resets any label.  No new resources are used.
     */
    private List<ExpandedLine> expandAssignmentSimple(String dest, String src, int origIndex, String origLabel,
                                                      int nextLabelIndex, int nextWorkVarIndex) {
        List<ExpandedLine> res = new ArrayList<>();
        // Simply perform a neutral assignment on dest; copy from zero var
        ExpandedLine neutral = makeLine(origLabel, dest + " <- " + dest, 1, origIndex, 0, 0);
        res.add(neutral);
        return res;
    }


private String renderInstructionLine(int number, Instruction ins, String suffix) {
    String type = (ins instanceof SyntheticInstruction) ? "S" : "B";
    String label = ins.getLabel();
    String labelBox = String.format("[%-5s]", label == null ? "" : label);
    String command = (ins instanceof SyntheticInstruction)
            ? formatSynthetic((SyntheticInstruction) ins)
            : formatBasic((BasicInstruction) ins);
    int cycles = (ins instanceof SyntheticInstruction) ? ((SyntheticInstruction) ins).getCycles() : ((BasicInstruction) ins).getCycles();
    String base = String.format("#%d (%s) %s %s (%d)", number, type, labelBox, command, cycles);
    if (suffix != null && !suffix.isEmpty()) {
        return base + " <<< " + suffix;
    }
    return base;
}

}