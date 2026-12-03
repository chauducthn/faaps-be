package vn.edu.fpt.faaps.academic.service;

import java.io.ByteArrayInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.xml.parsers.ParserConfigurationException;
import org.apache.poi.UnsupportedFileFormatException;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.openxml4j.exceptions.OpenXML4JException;
import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.util.XMLHelper;
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable;
import org.apache.poi.xssf.eventusermodel.XSSFReader;
import org.apache.poi.xssf.eventusermodel.XSSFSheetXMLHandler;
import org.apache.poi.xssf.model.StylesTable;
import org.apache.poi.xssf.usermodel.XSSFComment;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;

final class AttendanceFileParser {
    private AttendanceFileParser() {
    }

    static List<String[]> readLines(String fileName, InputStream in) throws IOException {
        return fileName.toLowerCase(Locale.ROOT).endsWith(".csv")
                ? readCsvLines(in)
                : readExcelLines(in);
    }

    static void validateHeaders(String[] header, List<String> expectedHeaders) {
        String expectedMessage = "The file must start with the columns: "
                + String.join(", ", expectedHeaders) + ".";
        if (header.length < expectedHeaders.size()) {
            throw new IllegalArgumentException(expectedMessage);
        }
        for (int i = 0; i < expectedHeaders.size(); i++) {
            String actual = header[i] == null ? "" : header[i].replace("\uFEFF", "").strip();
            if (!expectedHeaders.get(i).equalsIgnoreCase(actual)) {
                throw new IllegalArgumentException(expectedMessage);
            }
        }
    }

    static boolean isBlankRow(String[] cells) {
        if (cells == null || cells.length == 0) {
            return true;
        }
        for (String c : cells) {
            if (c != null && !c.isBlank()) {
                return false;
            }
        }
        return true;
    }

    static String cellAt(String[] cells, int index) {
        if (cells == null || index >= cells.length || cells[index] == null) {
            return "";
        }
        return cells[index].strip();
    }

    static Integer parseCount(String raw) {
        if (raw == null) {
            return null;
        }
        String clean = raw.strip();
        if (!clean.matches("^\\d+$")) {
            return null;
        }
        try {
            return Integer.parseInt(clean);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    private static List<String[]> readCsvLines(InputStream in) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            boolean first = true;
            while ((line = reader.readLine()) != null) {
                if (first) {
                    line = line.replaceFirst("^\uFEFF", "");
                    first = false;
                }
                rows.add(splitCsvLine(line));
            }
        }
        return rows;
    }

    private static String[] splitCsvLine(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (quoted) {
                if (ch == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cur.append('"');
                    i++;
                } else if (ch == '"') {
                    quoted = false;
                } else {
                    cur.append(ch);
                }
            } else if (ch == '"') {
                quoted = true;
            } else if (ch == ',') {
                cells.add(cur.toString().strip());
                cur.setLength(0);
            } else {
                cur.append(ch);
            }
        }
        cells.add(cur.toString().strip());
        return cells.toArray(new String[0]);
    }

    /**
     * Reads the first sheet. An .xlsx is streamed (SAX) rather than loaded as a whole workbook: a semester's
     * attendance file has tens of thousands of rows, and building every row and cell object first cost seconds
     * and hundreds of megabytes. Anything that is not an .xlsx (an old .xls) still goes through the workbook API.
     */
    private static List<String[]> readExcelLines(InputStream in) throws IOException {
        byte[] bytes = in.readAllBytes();
        try (OPCPackage pkg = OPCPackage.open(new ByteArrayInputStream(bytes))) {
            return readXlsxStreaming(pkg);
        } catch (UnsupportedFileFormatException | InvalidFormatException notXlsx) {
            return readWorkbookLines(new ByteArrayInputStream(bytes));
        }
    }

    private static List<String[]> readXlsxStreaming(OPCPackage pkg) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try {
            XSSFReader reader = new XSSFReader(pkg);
            ReadOnlySharedStringsTable strings = new ReadOnlySharedStringsTable(pkg);
            StylesTable styles;
            try {
                styles = reader.getStylesTable();
            } catch (Exception missing) {
                styles = null;
            }
            if (styles == null) {
                // Minimal writers omit styles.xml; the handler needs a table to format numbers.
                styles = new StylesTable();
            }
            XSSFReader.SheetIterator sheets = (XSSFReader.SheetIterator) reader.getSheetsData();
            if (!sheets.hasNext()) {
                return rows;
            }
            try (InputStream sheet = sheets.next()) {
                XMLReader parser = XMLHelper.newXMLReader();
                parser.setContentHandler(new XSSFSheetXMLHandler(
                        styles, null, strings, new RowCollector(rows), new DataFormatter(), false));
                parser.parse(new InputSource(sheet));
            }
        } catch (OpenXML4JException | SAXException | ParserConfigurationException e) {
            throw new IllegalArgumentException("The Excel file could not be read.", e);
        }
        return rows;
    }

    /** Collects each row's cell text by column, keeping blank rows so line numbers match the sheet. */
    private static final class RowCollector implements XSSFSheetXMLHandler.SheetContentsHandler {
        private final List<String[]> rows;
        private String[] current;

        RowCollector(List<String[]> rows) {
            this.rows = rows;
        }

        @Override
        public void startRow(int rowNum) {
            while (rows.size() < rowNum) {
                rows.add(new String[0]);
            }
            current = new String[5];
        }

        @Override
        public void endRow(int rowNum) {
            for (int c = 0; c < current.length; c++) {
                if (current[c] == null) {
                    current[c] = "";
                }
            }
            rows.add(current);
        }

        @Override
        public void cell(String cellReference, String formattedValue, XSSFComment comment) {
            int col = cellReference == null ? firstEmpty() : new CellReference(cellReference).getCol();
            if (col < 0) {
                return;
            }
            if (col >= current.length) {
                current = Arrays.copyOf(current, col + 1);
            }
            current[col] = formattedValue == null ? "" : formattedValue.strip();
        }

        private int firstEmpty() {
            for (int c = 0; c < current.length; c++) {
                if (current[c] == null) {
                    return c;
                }
            }
            return current.length;
        }
    }

    private static List<String[]> readWorkbookLines(InputStream in) throws IOException {
        List<String[]> rows = new ArrayList<>();
        try (Workbook wb = WorkbookFactory.create(in)) {
            Sheet sheet = wb.getSheetAt(0);
            if (sheet == null) {
                return rows;
            }
            int last = sheet.getLastRowNum();
            for (int r = 0; r <= last; r++) {
                Row row = sheet.getRow(r);
                if (row == null) {
                    rows.add(new String[0]);
                    continue;
                }
                int lastCell = Math.max(row.getLastCellNum(), (short) 5);
                String[] cells = new String[lastCell];
                for (int c = 0; c < lastCell; c++) {
                    cells[c] = getCellString(row.getCell(c));
                }
                rows.add(cells);
            }
        }
        return rows;
    }

    private static String getCellString(Cell cell) {
        if (cell == null) {
            return "";
        }
        if (cell.getCellType() == CellType.STRING) {
            return cell.getStringCellValue().strip();
        }
        if (cell.getCellType() == CellType.NUMERIC) {
            double val = cell.getNumericCellValue();
            return val == Math.floor(val) ? String.valueOf((long) val) : String.valueOf(val);
        }
        if (cell.getCellType() == CellType.BOOLEAN) {
            return String.valueOf(cell.getBooleanCellValue());
        }
        return "";
    }
}
