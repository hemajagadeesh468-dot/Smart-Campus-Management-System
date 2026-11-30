package com.campusiq;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

/** CampusIQ REST backend. Uses JDBC + SQLite and serves the supplied frontend. */
public class CampusIQServer {
 private static final int PORT=Integer.parseInt(System.getenv().getOrDefault("PORT","8080"));
 private static final String DB=System.getenv().getOrDefault("CAMPUSIQ_DB","campusiq.db");
 private static final String FACULTY_DB = System.getenv().getOrDefault(
    "CAMPUSIQ_FACULTY_DB",
    "C:/Users/Hema J/campus IQ/Faculty portal/backend/database/faculty_portal.db"
);
 private static final Path FRONT=Paths.get("../frontend").toAbsolutePath().normalize();
 private static final String FACULTY_API_BASE =
     System.getenv().getOrDefault("FACULTY_API_BASE", "").replaceAll("/+$", "");
 private static final String FACULTY_API_EMAIL =
     System.getenv().getOrDefault("FACULTY_API_EMAIL", "");
 private static final String FACULTY_API_PASSWORD =
     System.getenv().getOrDefault("FACULTY_API_PASSWORD", "");
 private static final HttpClient HTTP = HttpClient.newBuilder()
     .connectTimeout(Duration.ofSeconds(20))
     .build();
 private static final ObjectMapper JSON=new ObjectMapper();
 private static final Set<String> MODULES=Set.of("assignments","attendance","calendar","events","grievances","library","payments","quizzes","quiz_attempts","results","timetable","notifications","students","faculty","courses","resources","activities","bookings");
 private static final ConcurrentMap<String,Integer> SESSIONS=new ConcurrentHashMap<>();
 private static final BookingService BOOKINGS=new BookingService((resource,slot)->true);

 public static void main(String[] args) throws Exception {
  initializeDatabase();
  HttpServer server=HttpServer.create(new InetSocketAddress(PORT),0);
  server.createContext("/api", CampusIQServer::handleApi);
  server.createContext("/", CampusIQServer::serveFrontend);
  server.setExecutor(Executors.newFixedThreadPool(12));
  System.out.println("CampusIQ Java backend running at http://localhost:"+PORT);
  System.out.println("Demo login: student@gmu.edu / Student@123");
  server.start();
 }
 private static Connection connect() throws SQLException { return DriverManager.getConnection("jdbc:sqlite:"+DB); }
 private static Connection connectFacultyDb() throws SQLException {
    Connection c = DriverManager.getConnection("jdbc:sqlite:" + FACULTY_DB);
    try (Statement s = c.createStatement()) {
        s.execute("PRAGMA busy_timeout=5000");
    }
    return c;
}
 private static void initializeDatabase() throws Exception {
  Class.forName("org.sqlite.JDBC");
  try(Connection c=connect(); Statement s=c.createStatement()) {
   s.execute("PRAGMA foreign_keys=ON");
   s.execute("CREATE TABLE IF NOT EXISTS students(id INTEGER PRIMARY KEY AUTOINCREMENT, student_id TEXT UNIQUE NOT NULL, name TEXT NOT NULL, email TEXT UNIQUE NOT NULL, password_hash TEXT NOT NULL, department TEXT DEFAULT 'CSE - Data Science', semester TEXT DEFAULT '3', phone TEXT DEFAULT '')");
   s.execute("CREATE TABLE IF NOT EXISTS campus_records(id INTEGER PRIMARY KEY AUTOINCREMENT, owner_id INTEGER, module TEXT NOT NULL, data TEXT NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, FOREIGN KEY(owner_id) REFERENCES students(id))");
   s.execute("""
    CREATE TABLE IF NOT EXISTS assignment_submissions (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        assignment_id INTEGER NOT NULL,
        faculty_id TEXT NOT NULL,
        owner_id INTEGER NOT NULL,
        student_id TEXT NOT NULL,
        student_name TEXT NOT NULL,
        student_email TEXT NOT NULL,
        original_file_name TEXT NOT NULL,
        stored_file_name TEXT NOT NULL,
        submitted_at TEXT NOT NULL,
        status TEXT DEFAULT 'Pending Review',
        marks REAL,
        feedback TEXT DEFAULT '',
        reviewed_at TEXT,
        UNIQUE(faculty_id, assignment_id, owner_id),
        FOREIGN KEY(owner_id) REFERENCES students(id)
    )
    """);
   s.execute("CREATE INDEX IF NOT EXISTS idx_records_owner_module ON campus_records(owner_id,module)");
   try(PreparedStatement p=c.prepareStatement("SELECT id FROM students WHERE email=?")){p.setString(1,"student@gmu.edu");try(ResultSet r=p.executeQuery()){if(!r.next())try(PreparedStatement ins=c.prepareStatement("INSERT INTO students(student_id,name,email,password_hash) VALUES(?,?,?,?)")){ins.setString(1,"GMU2026001");ins.setString(2,"Demo Student");ins.setString(3,"student@gmu.edu");ins.setString(4,PasswordUtil.hash("Student@123"));ins.executeUpdate();}}}
  }
 }
 private static void handleApi(HttpExchange x) throws IOException {
  try {
   String path=x.getRequestURI().getPath().substring(4); // remove /api
   String method=x.getRequestMethod();
   if(path.equals("/health")){sendJson(x,200,Map.of("status","ok","service","CampusIQ Java JDBC API"));return;}
   if(path.equals("/login")&&method.equals("POST")){login(x);return;}
   if(path.equals("/logout")&&method.equals("POST")){String token=cookie(x,"CAMPUSIQ_SESSION");if(token!=null)SESSIONS.remove(token);send(x,200,"Signed out.","text/plain; charset=utf-8");return;}
   Integer owner=authenticatedOwner(x);
   if(owner==null){sendJson(x,401,Map.of("error","Please sign in first."));return;}
   if(path.equals("/me")&&method.equals("GET")){sendJson(x,200,student(owner));return;}
   if(path.equals("/profile")&&method.equals("PATCH")){Map<String,Object> data=readJson(x);updateProfile(owner,data);sendJson(x,200,student(owner));return;}
   if(path.equals("/dashboard")&&method.equals("GET")){sendJson(x,200,dashboard(owner));return;}
   String[] bits = path.split("/");
   // FACULTY ASSIGNMENTS - STUDENT VIEW
    if (path.equals("/assignments") && method.equals("GET")) {
        listFacultyAssignments(x, owner);
        return;
    }

    // STUDENT ASSIGNMENT SUBMISSION
    if (bits.length == 4
            && bits[1].equals("assignments")
            && bits[3].equals("submit")
            && method.equals("POST")) {
        submitAssignment(x, owner, bits[2]);
        return;
    }
  
   if(bits.length>=2 && bits[1].equals("bookings") && method.equals("POST")) { Map<String,Object> d=readJson(x); Map<String,Object> b=BOOKINGS.book(str(d,"resource"),str(d,"slot"),String.valueOf(owner)); createRecord(owner,"bookings",b); sendJson(x,201,b); return; }
   if(bits.length>=2 && MODULES.contains(bits[1])) { String module=bits[1]; if(bits.length==2){records(x,owner,module,method);return;} if(bits.length==3){record(x,owner,module,bits[2],method);return;} }
   sendJson(x,404,Map.of("error","API route not found."));
  } catch(IllegalArgumentException e){sendJson(x,400,Map.of("error",e.getMessage()));}
    catch(IllegalStateException e){sendJson(x,409,Map.of("error",e.getMessage()));}
    catch(Exception e){e.printStackTrace();sendJson(x,500,Map.of("error","Server error: "+e.getMessage()));}
 }
 private static void login(HttpExchange x) throws Exception {
  String raw=new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8); Map<String,String> form=parseForm(raw);
  String email=form.getOrDefault("email","").trim().toLowerCase(), password=form.getOrDefault("password","");
  try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT id,password_hash FROM students WHERE lower(email)=?")){p.setString(1,email);try(ResultSet r=p.executeQuery()){
   if(!r.next()||!PasswordUtil.verify(password,r.getString("password_hash"))){send(x,401,"Invalid student email or password.","text/plain; charset=utf-8");return;}
   String token=UUID.randomUUID().toString();SESSIONS.put(token,r.getInt("id"));x.getResponseHeaders().add("Set-Cookie","CAMPUSIQ_SESSION="+token+"; Path=/; HttpOnly; SameSite=Lax");send(x,200,"Login successful.","text/plain; charset=utf-8");
  }}
 }
 // GET FACULTY-CREATED ASSIGNMENTS FOR A STUDENT
private static void listFacultyAssignments(HttpExchange x, int owner) throws Exception {

    if (FACULTY_API_BASE.isBlank()) {
        listFacultyAssignmentsLocal(x, owner);
        return;
    }

    if (FACULTY_API_EMAIL.isBlank() || FACULTY_API_PASSWORD.isBlank()) {
        throw new IllegalStateException("Faculty API credentials are not configured.");
    }

    HttpRequest loginRequest = HttpRequest.newBuilder()
        .uri(URI.create(FACULTY_API_BASE + "/login"))
        .header("Content-Type", "application/json")
        .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
            Map.of("email", FACULTY_API_EMAIL, "password", FACULTY_API_PASSWORD)
        )))
        .build();

    HttpResponse<String> loginResponse =
        HTTP.send(loginRequest, HttpResponse.BodyHandlers.ofString());

    if (loginResponse.statusCode() != 200) {
        throw new IllegalStateException("Faculty API login failed. HTTP " + loginResponse.statusCode());
    }

    String token = JSON.readTree(loginResponse.body()).path("token").asText();

    if (token.isBlank()) {
        throw new IllegalStateException("Faculty API did not return an access token.");
    }

    HttpRequest assignmentsRequest = HttpRequest.newBuilder()
        .uri(URI.create(FACULTY_API_BASE + "/assignments"))
        .header("Authorization", "Bearer " + token)
        .GET()
        .build();

    HttpResponse<String> assignmentsResponse =
        HTTP.send(assignmentsRequest, HttpResponse.BodyHandlers.ofString());

    if (assignmentsResponse.statusCode() != 200) {
        throw new IllegalStateException("Could not load Faculty assignments. HTTP "
            + assignmentsResponse.statusCode());
    }

    com.fasterxml.jackson.databind.JsonNode root =
        JSON.readTree(assignmentsResponse.body());

    com.fasterxml.jackson.databind.JsonNode rows =
        root.isArray() ? root : root.path("items");

    List<Map<String, Object>> assignments = new ArrayList<>();
    Map<String, Object> studentInfo = student(owner);

    for (com.fasterxml.jackson.databind.JsonNode r : rows) {
        long assignmentId = r.path("id").asLong();
        String facultyId = r.path("faculty_id").asText();

        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", assignmentId);
        item.put("facultyId", facultyId);
        item.put("title", r.path("title").asText(""));
        item.put("course", r.path("course").asText(""));
        item.put("description", r.path("description").asText(""));
        item.put("dueDate", r.path("due_date").asText(""));
        item.put("maximumMarks", r.path("maximum_marks").asInt());
        item.put("status", r.path("status").asText(""));
        item.put("submissions", r.path("submissions").asInt());
        item.put("totalStudents", r.path("total_students").asInt());

        try (
            Connection c = connect();
            PreparedStatement p = c.prepareStatement(
                "SELECT id, submitted_at, status, marks, feedback " +
                "FROM assignment_submissions " +
                "WHERE assignment_id=? AND faculty_id=? AND owner_id=?"
            )
        ) {
            p.setLong(1, assignmentId);
            p.setString(2, facultyId);
            p.setInt(3, owner);

            try (ResultSet submission = p.executeQuery()) {
                if (submission.next()) {
                    item.put("submissionId", submission.getLong("id"));
                    item.put("submittedAt", submission.getString("submitted_at"));
                    item.put("submissionStatus", submission.getString("status"));
                    item.put("marks", submission.getObject("marks"));
                    item.put("feedback", submission.getString("feedback"));
                    item.put("submitted", true);
                } else {
                    item.put("submissionId", null);
                    item.put("submissionStatus", "Not Submitted");
                    item.put("submitted", false);
                }
            }
        }

        assignments.add(item);
    }

    sendJson(x, 200, Map.of("items", assignments));
}
private static void listFacultyAssignmentsLocal(HttpExchange x, int owner) throws Exception {

    List<Map<String, Object>> assignments = new ArrayList<>();

    Map<String, Object> studentInfo = student(owner);
    String studentId = String.valueOf(studentInfo.get("studentId"));

    try (
        Connection facultyConnection = connectFacultyDb();
        PreparedStatement p = facultyConnection.prepareStatement(
            "SELECT id, faculty_id, title, course, description, " +
            "due_date, maximum_marks, status, submissions, total_students " +
            "FROM assignments ORDER BY id DESC"
        );
        ResultSet r = p.executeQuery()
    ) {
        while (r.next()) {

            long assignmentId = r.getLong("id");
            String facultyId = r.getString("faculty_id");

            Map<String, Object> item = new LinkedHashMap<>();

            item.put("id", assignmentId);
            item.put("facultyId", facultyId);
            item.put("title", r.getString("title"));
            item.put("course", r.getString("course"));
            item.put("description", r.getString("description"));
            item.put("dueDate", r.getString("due_date"));
            item.put("maximumMarks", r.getInt("maximum_marks"));
            item.put("status", r.getString("status"));
            item.put("totalStudents", r.getInt("total_students"));

            try (
                Connection studentConnection = connect();
                PreparedStatement submissionQuery = studentConnection.prepareStatement(
                    "SELECT id, submitted_at, status, marks, feedback " +
                    "FROM assignment_submissions " +
                    "WHERE assignment_id=? AND faculty_id=? AND owner_id=?"
                )
            ) {
                submissionQuery.setLong(1, assignmentId);
                submissionQuery.setString(2, facultyId);
                submissionQuery.setInt(3, owner);

                try (ResultSet submission = submissionQuery.executeQuery()) {

                    if (submission.next()) {
                        item.put("submissionId", submission.getLong("id"));
                        item.put("submittedAt", submission.getString("submitted_at"));
                        item.put("submissionStatus", submission.getString("status"));
                        item.put("marks", submission.getObject("marks"));
                        item.put("feedback", submission.getString("feedback"));
                        item.put("submitted", true);
                    } else {
                        item.put("submissionId", null);
                        item.put("submissionStatus", "Not Submitted");
                        item.put("submitted", false);
                    }
                }
            }

            assignments.add(item);
        }
    }

    sendJson(x, 200, Map.of("items", assignments));
}

// STUDENT ASSIGNMENT FILE UPLOAD
private static void submitAssignment(
        HttpExchange x, int owner, String assignmentIdText) throws Exception {

    long assignmentId;
    try {
        assignmentId = Long.parseLong(assignmentIdText);
        if (assignmentId <= 0) throw new NumberFormatException();
    } catch (NumberFormatException e) {
        throw new IllegalArgumentException("Invalid assignment ID.");
    }

    Map<String, Object> body = readJson(x);
    String fileName = str(body, "fileName").trim();
    String base64 = str(body, "contentBase64");

    if (fileName.isBlank() || base64.isBlank()) {
        throw new IllegalArgumentException("Please select a file.");
    }

    String safeName = Paths.get(fileName).getFileName().toString();
    String extension = safeName.contains(".")
        ? safeName.substring(safeName.lastIndexOf(".")).toLowerCase(Locale.ROOT)
        : "";

    Set<String> allowed = Set.of(
        ".pdf", ".doc", ".docx", ".zip", ".txt",
        ".java", ".html", ".css", ".js"
    );

    if (!allowed.contains(extension)) {
        throw new IllegalArgumentException("Unsupported file type.");
    }

    byte[] fileBytes;
    try {
        fileBytes = Base64.getDecoder().decode(base64);
    } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException("Invalid uploaded file data.");
    }

    if (fileBytes.length == 0 || fileBytes.length > 5 * 1024 * 1024) {
        throw new IllegalArgumentException("File must be between 1 byte and 5 MB.");
    }

    String facultyId;
    String facultyToken = null;

    if (!FACULTY_API_BASE.isBlank()) {
        if (FACULTY_API_EMAIL.isBlank() || FACULTY_API_PASSWORD.isBlank()) {
            throw new IllegalStateException("Faculty API credentials are not configured.");
        }

        HttpRequest loginRequest = HttpRequest.newBuilder()
            .uri(URI.create(FACULTY_API_BASE + "/login"))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(
                Map.of("email", FACULTY_API_EMAIL, "password", FACULTY_API_PASSWORD)
            )))
            .build();

        HttpResponse<String> loginResponse =
            HTTP.send(loginRequest, HttpResponse.BodyHandlers.ofString());

        if (loginResponse.statusCode() != 200) {
            throw new IllegalStateException("Faculty API login failed.");
        }

        facultyToken = JSON.readTree(loginResponse.body()).path("token").asText();

        if (facultyToken.isBlank()) {
            throw new IllegalStateException("Faculty API did not return an access token.");
        }

        HttpRequest assignmentsRequest = HttpRequest.newBuilder()
            .uri(URI.create(FACULTY_API_BASE + "/assignments"))
            .header("Authorization", "Bearer " + facultyToken)
            .GET()
            .build();

        HttpResponse<String> assignmentsResponse =
            HTTP.send(assignmentsRequest, HttpResponse.BodyHandlers.ofString());

        if (assignmentsResponse.statusCode() != 200) {
            throw new IllegalStateException("Could not verify Faculty assignment.");
        }

        com.fasterxml.jackson.databind.JsonNode root =
            JSON.readTree(assignmentsResponse.body());

        com.fasterxml.jackson.databind.JsonNode rows =
            root.isArray() ? root : root.path("items");

        facultyId = null;

        for (com.fasterxml.jackson.databind.JsonNode row : rows) {
            if (row.path("id").asLong() == assignmentId) {
                facultyId = row.path("faculty_id").asText();

                if (!"Active".equalsIgnoreCase(row.path("status").asText())) {
                    throw new IllegalArgumentException("This assignment is closed.");
                }
                break;
            }
        }

        if (facultyId == null || facultyId.isBlank()) {
            throw new IllegalArgumentException("Assignment not found.");
        }

    } else {
        try (
            Connection c = connectFacultyDb();
            PreparedStatement p = c.prepareStatement(
                "SELECT faculty_id, status FROM assignments WHERE id=?"
            )
        ) {
            p.setLong(1, assignmentId);

            try (ResultSet r = p.executeQuery()) {
                if (!r.next()) {
                    throw new IllegalArgumentException("Assignment not found.");
                }

                facultyId = r.getString("faculty_id");

                if (!"Active".equalsIgnoreCase(r.getString("status"))) {
                    throw new IllegalArgumentException("This assignment is closed.");
                }
            }
        }
    }

    Map<String, Object> studentInfo = student(owner);
    String studentId = String.valueOf(studentInfo.get("studentId"));
    String studentName = String.valueOf(studentInfo.get("name"));
    String studentEmail = String.valueOf(studentInfo.get("email"));

    String storedName = UUID.randomUUID().toString() + extension;
    Path uploadDirectory = Paths.get(
        System.getenv().getOrDefault("CAMPUSIQ_UPLOADS", "uploads/assignments")
    ).toAbsolutePath().normalize();

    Files.createDirectories(uploadDirectory);

    Path uploadedFile = uploadDirectory.resolve(storedName).normalize();

    if (!uploadedFile.startsWith(uploadDirectory)) {
        throw new IllegalArgumentException("Invalid upload path.");
    }

    Files.write(uploadedFile, fileBytes);
    String submittedAt = Instant.now().toString();

    try (Connection c = connect()) {
        c.setAutoCommit(false);

        try (PreparedStatement p = c.prepareStatement(
            "INSERT INTO assignment_submissions " +
            "(assignment_id, faculty_id, owner_id, student_id, student_name, " +
            "student_email, original_file_name, stored_file_name, submitted_at, status) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 'Pending Review') " +
            "ON CONFLICT(faculty_id, assignment_id, owner_id) DO UPDATE SET " +
            "student_id=excluded.student_id, " +
            "student_name=excluded.student_name, " +
            "student_email=excluded.student_email, " +
            "original_file_name=excluded.original_file_name, " +
            "stored_file_name=excluded.stored_file_name, " +
            "submitted_at=excluded.submitted_at, " +
            "status='Pending Review', marks=NULL, feedback='', reviewed_at=NULL"
        )) {
            p.setLong(1, assignmentId);
            p.setString(2, facultyId);
            p.setInt(3, owner);
            p.setString(4, studentId);
            p.setString(5, studentName);
            p.setString(6, studentEmail);
            p.setString(7, safeName);
            p.setString(8, storedName);
            p.setString(9, submittedAt);
            p.executeUpdate();
        }

        c.commit();
    } catch (Exception e) {
        Files.deleteIfExists(uploadedFile);
        throw e;
    }

    long submissionCount = 0;

    try (
        Connection c = connect();
        PreparedStatement p = c.prepareStatement(
            "SELECT COUNT(*) FROM assignment_submissions WHERE assignment_id=? AND faculty_id=?"
        )
    ) {
        p.setLong(1, assignmentId);
        p.setString(2, facultyId);

        try (ResultSet r = p.executeQuery()) {
            if (r.next()) submissionCount = r.getLong(1);
        }
    }

    if (!FACULTY_API_BASE.isBlank()) {
        HttpRequest updateRequest = HttpRequest.newBuilder()
            .uri(URI.create(FACULTY_API_BASE + "/assignments/" + assignmentId))
            .header("Authorization", "Bearer " + facultyToken)
            .header("Content-Type", "application/json")
            .method("PATCH", HttpRequest.BodyPublishers.ofString(
                JSON.writeValueAsString(Map.of("submissions", submissionCount))
            ))
            .build();

        HttpResponse<String> updateResponse =
            HTTP.send(updateRequest, HttpResponse.BodyHandlers.ofString());

        if (updateResponse.statusCode() != 200) {
            throw new IllegalStateException(
                "Submission saved, but Faculty count update failed. HTTP "
                + updateResponse.statusCode()
            );
        }
    } else {
        try (
            Connection c = connectFacultyDb();
            PreparedStatement p = c.prepareStatement(
                "UPDATE assignments SET submissions=? WHERE id=? AND faculty_id=?"
            )
        ) {
            p.setLong(1, submissionCount);
            p.setLong(2, assignmentId);
            p.setString(3, facultyId);
            p.executeUpdate();
        }
    }

    sendJson(x, 201, Map.of(
        "message", "Assignment submitted successfully.",
        "status", "Pending Review",
        "fileName", safeName
    ));
}
private static void records(HttpExchange x,int owner,String module,String method)throws Exception{
  if(method.equals("GET")){List<Map<String,Object>> rows=listRecords(owner,module); // Collections + Streams used to normalize response
   List<Map<String,Object>> ordered=rows.stream().sorted(Comparator.comparing(m->String.valueOf(m.get("id")))).collect(Collectors.toList());sendJson(x,200,Map.of("items",ordered));return;}
  if(method.equals("POST")){Map<String,Object> data=readJson(x);long id=createRecord(owner,module,data);Map<String,Object> result=new LinkedHashMap<>(data);result.put("id",id);sendJson(x,201,Map.of("message","Saved successfully.","item",result));return;}
  sendJson(x,405,Map.of("error","Method not allowed."));
 }
 private static void record(HttpExchange x,int owner,String module,String idText,String method)throws Exception{
  long id=Long.parseLong(idText);
  if(method.equals("GET")){Map<String,Object> row=getRecord(owner,module,id);if(row==null){sendJson(x,404,Map.of("error","Record not found."));return;}sendJson(x,200,Map.of("item",row));return;}
  if(method.equals("DELETE")){boolean ok=deleteRecord(owner,module,id);sendJson(x,ok?200:404,Map.of("message",ok?"Deleted successfully.":"Record not found."));return;}
  if(method.equals("PUT")||method.equals("PATCH")){Map<String,Object> incoming=readJson(x);Map<String,Object> old=getRecord(owner,module,id);if(old==null){sendJson(x,404,Map.of("error","Record not found."));return;}old.remove("id");if(method.equals("PATCH"))old.putAll(incoming);else old=incoming;updateRecord(owner,module,id,old);old.put("id",id);sendJson(x,200,Map.of("message","Updated successfully.","item",old));return;}
  sendJson(x,405,Map.of("error","Method not allowed."));
 }
 private static long createRecord(int owner,String module,Map<String,Object> data)throws Exception{
  String now=Instant.now().toString();try(Connection c=connect();PreparedStatement p=c.prepareStatement("INSERT INTO campus_records(owner_id,module,data,created_at,updated_at) VALUES(?,?,?,?,?)",Statement.RETURN_GENERATED_KEYS)){p.setInt(1,owner);p.setString(2,module);p.setString(3,JSON.writeValueAsString(data));p.setString(4,now);p.setString(5,now);p.executeUpdate();try(ResultSet r=p.getGeneratedKeys()){if(r.next())return r.getLong(1);}}
  throw new SQLException("Could not create record.");
 }
 private static List<Map<String,Object>> listRecords(int owner,String module)throws Exception{
  List<Map<String,Object>> out=new ArrayList<>();try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT id,data,created_at,updated_at FROM campus_records WHERE owner_id=? AND module=? ORDER BY id DESC")){p.setInt(1,owner);p.setString(2,module);try(ResultSet r=p.executeQuery()){while(r.next()){Map<String,Object>d=JSON.readValue(r.getString("data"),new TypeReference<>(){});d.put("id",r.getLong("id"));d.put("createdAt",r.getString("created_at"));d.put("updatedAt",r.getString("updated_at"));out.add(d);}}}return out;
 }
 private static Map<String,Object> getRecord(int owner,String module,long id)throws Exception{try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT id,data FROM campus_records WHERE owner_id=? AND module=? AND id=?")){p.setInt(1,owner);p.setString(2,module);p.setLong(3,id);try(ResultSet r=p.executeQuery()){if(!r.next())return null;Map<String,Object>d=JSON.readValue(r.getString("data"),new TypeReference<>(){});d.put("id",r.getLong("id"));return d;}}}
 private static boolean deleteRecord(int owner,String module,long id)throws Exception{try(Connection c=connect();PreparedStatement p=c.prepareStatement("DELETE FROM campus_records WHERE owner_id=? AND module=? AND id=?")){p.setInt(1,owner);p.setString(2,module);p.setLong(3,id);return p.executeUpdate()>0;}}
 private static void updateRecord(int owner,String module,long id,Map<String,Object>d)throws Exception{try(Connection c=connect();PreparedStatement p=c.prepareStatement("UPDATE campus_records SET data=?,updated_at=? WHERE owner_id=? AND module=? AND id=?")){p.setString(1,JSON.writeValueAsString(d));p.setString(2,Instant.now().toString());p.setInt(3,owner);p.setString(4,module);p.setLong(5,id);if(p.executeUpdate()==0)throw new IllegalArgumentException("Record not found.");}}
 private static Map<String,Object> student(int id)throws Exception{try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT id,student_id,name,email,department,semester,phone FROM students WHERE id=?")){p.setInt(1,id);try(ResultSet r=p.executeQuery()){if(!r.next())return Map.of();Map<String,Object>m=new LinkedHashMap<>();m.put("id",r.getInt("id"));m.put("studentId",r.getString("student_id"));m.put("name",r.getString("name"));m.put("email",r.getString("email"));m.put("department",r.getString("department"));m.put("semester",r.getString("semester"));m.put("phone",r.getString("phone"));return m;}}}
 private static void updateProfile(int id,Map<String,Object>d)throws Exception{Set<String> allowed=Set.of("name","phone","department","semester");for(String key:d.keySet())if(!allowed.contains(key))throw new IllegalArgumentException("Profile field not allowed: "+key);if(d.containsKey("name")&&String.valueOf(d.get("name")).isBlank())throw new IllegalArgumentException("Name cannot be empty.");try(Connection c=connect()){for(String key:d.keySet())try(PreparedStatement p=c.prepareStatement("UPDATE students SET "+key+"=? WHERE id=?")){p.setString(1,String.valueOf(d.get(key)));p.setInt(2,id);p.executeUpdate();}}}
 private static Map<String,Object> dashboard(int owner)throws Exception{Map<String,Object> counts=new TreeMap<>();try(Connection c=connect();PreparedStatement p=c.prepareStatement("SELECT module,COUNT(*) total FROM campus_records WHERE owner_id=? GROUP BY module")){p.setInt(1,owner);try(ResultSet r=p.executeQuery()){while(r.next())counts.put(r.getString("module"),r.getInt("total"));}}return Map.of("student",student(owner),"counts",counts);}
 private static Integer authenticatedOwner(HttpExchange x){String token=cookie(x,"CAMPUSIQ_SESSION");return token==null?null:SESSIONS.get(token);}
 private static String cookie(HttpExchange x,String name){String c=x.getRequestHeaders().getFirst("Cookie");if(c==null)return null;for(String item:c.split(";")){String[]p=item.trim().split("=",2);if(p.length==2&&p[0].equals(name))return p[1];}return null;}
 private static Map<String,String> parseForm(String raw)throws Exception{Map<String,String>m=new HashMap<>();for(String pair:raw.split("&")){String[]p=pair.split("=",2);if(p.length>0)m.put(URLDecoder.decode(p[0],"UTF-8"),p.length>1?URLDecoder.decode(p[1],"UTF-8"):"");}return m;}
 private static Map<String,Object> readJson(HttpExchange x)throws Exception{Map<String,Object>m=JSON.readValue(x.getRequestBody(),new TypeReference<>(){});if(m==null||m.isEmpty())throw new IllegalArgumentException("JSON request body is required.");return m;}
 private static String str(Map<String,Object>m,String k){return String.valueOf(m.getOrDefault(k,""));}
 private static void serveFrontend(HttpExchange x)throws IOException{String path=x.getRequestURI().getPath();if(path.equals("/"))path="/login.html";Path file=FRONT.resolve(path.substring(1)).normalize();if(!file.startsWith(FRONT)||!Files.isRegularFile(file)){send(x,404,"Frontend file not found. Put the supplied pages in the frontend folder.","text/plain; charset=utf-8");return;}String type=Files.probeContentType(file);if(type==null)type="application/octet-stream";byte[]b=Files.readAllBytes(file);x.getResponseHeaders().set("Content-Type",type);x.sendResponseHeaders(200,b.length);try(OutputStream o=x.getResponseBody()){o.write(b);}}
 private static void sendJson(HttpExchange x,int status,Object body)throws IOException{send(x,status,JSON.writeValueAsString(body),"application/json; charset=utf-8");}
 private static void send(HttpExchange x,int status,String body,String type)throws IOException{byte[]b=body.getBytes(StandardCharsets.UTF_8);x.getResponseHeaders().set("Content-Type",type);x.getResponseHeaders().set("X-Content-Type-Options","nosniff");x.sendResponseHeaders(status,b.length);try(OutputStream o=x.getResponseBody()){o.write(b);}}
}
