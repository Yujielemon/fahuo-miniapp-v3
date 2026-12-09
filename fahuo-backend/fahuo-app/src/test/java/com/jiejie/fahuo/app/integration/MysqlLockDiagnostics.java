package com.jiejie.fahuo.app.integration;

import org.junit.jupiter.api.extension.*;
import org.testcontainers.containers.MySQLContainer;

import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;

/** Test-only, bounded collection from the disposable MySQL container.
 * Never use the application datasource or persist raw SQL, physical records or credentials.
 */
final class MysqlLockDiagnostics implements BeforeEachCallback, AfterEachCallback, TestExecutionExceptionHandler {
    private final MySQLContainer<?> mysql;
    private volatile Session current;
    private boolean diagnosticGrantReady;

    // Grant only inside the disposable container, via its local root socket.
    // The application JDBC account is already known to work through the mapped port.
    private synchronized void prepareDiagnosticAccount() throws Exception {
        if(diagnosticGrantReady)return;
        if(!mysql.isRunning())throw new SQLException("Test container not running");
        if(!"test".equals(mysql.getUsername()))throw new SQLException("Unexpected test account");
        var result=mysql.execInContainer("sh","-c",
                "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql --protocol=socket -uroot -e \"GRANT PROCESS ON *.* TO 'test'@'%'; GRANT SELECT ON performance_schema.* TO 'test'@'%';\"");
        if(result.getExitCode()!=0)throw new SQLException("Test diagnostic grant failed","HY000");
        diagnosticGrantReady=true;
    }
    MysqlLockDiagnostics(MySQLContainer<?> mysql){this.mysql=Objects.requireNonNull(mysql);}

    @Override public void beforeEach(ExtensionContext context){
        Session s=new Session(context.getRequiredTestClass().getSimpleName(),context.getRequiredTestMethod().getName());
        current=s;
        try{
            prepareDiagnosticAccount();
            try(Connection c=connect()){
                s.baseline=counter(c);
                s.timeoutBaseline=metric(c,"lock_timeouts");
            }
        }catch(Exception e){s.note("baseline",e);}
        s.executor=Executors.newSingleThreadScheduledExecutor(r->{
            Thread t=new Thread(r,"mysql-lock-diagnostics");t.setDaemon(true);return t;
        });
        s.executor.scheduleWithFixedDelay(()->sample(s),0,500,TimeUnit.MILLISECONDS);
    }

    @Override public void handleTestExecutionException(ExtensionContext context,Throwable failure)throws Throwable{
        Session s=current;
        if(s!=null){
            s.failure=failure;
            try{capture(s,"unexpected-failure",failure);}catch(Exception e){s.note("capture",e);}
        }
        throw failure;
    }

    @Override public void afterEach(ExtensionContext context){
        Session s=current;
        if(s==null)return;
        try{
            s.executor.shutdownNow();
            try{s.executor.awaitTermination(4,TimeUnit.SECONDS);}
            catch(InterruptedException e){Thread.currentThread().interrupt();}
            Throwable failure=context.getExecutionException().orElse(s.failure);
            try(Connection c=connect()){
                if(s.baseline>=0&&counter(c)>s.baseline&&!s.expectedDeadlock)
                    capture(s,"unexpected-deadlock-counter",failure);
                else if(failure!=null&&s.failure==null)capture(s,"lifecycle-failure",failure);
            }catch(Exception e){
                s.note("after-test",e);
                if(failure!=null)try{capture(s,"lifecycle-failure",failure);}catch(Exception ignored){}
            }
        }finally{current=null;}
    }

    void verifyDeadlock()throws Exception{
        Session s=Objects.requireNonNull(current);
        Evidence e=capture(s,"expected-deadlock",null);
        if(!e.newDeadlock()||!e.graph().contains("TRANSACTION:")||
                !e.graph().contains("WAITING FOR THIS LOCK TO BE GRANTED:")||
                !e.graph().contains("WE ROLL BACK TRANSACTION")||!e.graph().contains("index="))
            throw new AssertionError("MySQL deadlock graph not captured; inspect mysql-lock-diagnostics");
        s.expectedDeadlock=true;
    }

    // R4 must prove zero unexpected deadlocks, not merely zero propagated exceptions.
    void verifyNoUnexpectedDeadlocks() throws Exception {
        Session s=Objects.requireNonNull(current);
        long after,timeouts;
        try(Connection c=connect()){after=counter(c);timeouts=metric(c,"lock_timeouts");}
        if(s.baseline<0||after!=s.baseline||s.timeoutBaseline<0||timeouts!=s.timeoutBaseline){
            capture(s,"unexpected-deadlock-counter",null);
            throw new AssertionError("R4 lock counters unavailable or increased: deadlocks="+s.baseline+"/"+after
                    +" timeouts="+s.timeoutBaseline+"/"+timeouts);
        }
        capture(s,"pressure-accepted",null);
    }

    void verifyTimeout(Throwable failure)throws Exception{
        if(!hasCode(failure,1205))throw new AssertionError("Expected MySQL 1205");
        capture(Objects.requireNonNull(current),"expected-timeout",failure);
    }

    private Connection connect()throws SQLException{
        if(!mysql.isRunning())throw new SQLException("Test container not running");
        Properties p=new Properties();
        p.setProperty("user",mysql.getUsername());p.setProperty("password",mysql.getPassword());
        p.setProperty("connectTimeout","2000");p.setProperty("socketTimeout","3000");
        return DriverManager.getConnection(mysql.getJdbcUrl(),p);
    }
    private static Statement statement(Connection c)throws SQLException{
        Statement s=c.createStatement();s.setQueryTimeout(2);return s;
    }
    private static long counter(Connection c)throws SQLException{return metric(c,"lock_deadlocks");}
    // MySQL Community 8.4 exposes these InnoDB counters in INNODB_METRICS,
    // not the MariaDB/Percona-specific global status name used previously.
    private static long metric(Connection c,String name)throws SQLException{
        try(PreparedStatement p=c.prepareStatement("SELECT `COUNT`,STATUS FROM INFORMATION_SCHEMA.INNODB_METRICS WHERE NAME=?")){
            p.setQueryTimeout(2);p.setString(1,name);
            try(ResultSet r=p.executeQuery()){
                if(!r.next()||!"enabled".equalsIgnoreCase(r.getString(2)))
                    throw new SQLException("Required InnoDB metric unavailable or disabled","HY000");
                long value=r.getLong(1);
                if(r.wasNull()||value<0)throw new SQLException("Invalid InnoDB metric","HY000");
                return value;
            }
        }
    }

    private static final String WAITS="""
        SELECT w.REQUESTING_ENGINE_TRANSACTION_ID,w.BLOCKING_ENGINE_TRANSACTION_ID,
               w.REQUESTING_THREAD_ID,w.BLOCKING_THREAD_ID,
               a.OBJECT_NAME,a.INDEX_NAME,a.LOCK_TYPE,a.LOCK_MODE,a.LOCK_STATUS,
               b.OBJECT_NAME,b.INDEX_NAME,b.LOCK_TYPE,b.LOCK_MODE,b.LOCK_STATUS,
               ea.DIGEST_TEXT,eb.DIGEST_TEXT
        FROM performance_schema.data_lock_waits w
        JOIN performance_schema.data_locks a ON a.ENGINE=w.ENGINE AND a.ENGINE_LOCK_ID=w.REQUESTING_ENGINE_LOCK_ID
        JOIN performance_schema.data_locks b ON b.ENGINE=w.ENGINE AND b.ENGINE_LOCK_ID=w.BLOCKING_ENGINE_LOCK_ID
        LEFT JOIN performance_schema.events_statements_current ea ON ea.THREAD_ID=w.REQUESTING_THREAD_ID
        LEFT JOIN performance_schema.events_statements_current eb ON eb.THREAD_ID=w.BLOCKING_THREAD_ID
        WHERE a.OBJECT_SCHEMA=? AND b.OBJECT_SCHEMA=? LIMIT 40
        """;
    private void sample(Session s){
        try(Connection c=connect();PreparedStatement p=c.prepareStatement(WAITS)){
            p.setQueryTimeout(2);p.setString(1,mysql.getDatabaseName());p.setString(2,mysql.getDatabaseName());
            StringBuilder b=new StringBuilder();
            try(ResultSet r=p.executeQuery()){
                while(r.next())b.append("request_trx=").append(r.getLong(1)).append(" blocker_trx=").append(r.getLong(2))
                    .append(" request_thread=").append(r.getLong(3)).append(" blocker_thread=").append(r.getLong(4))
                    .append("\n request=").append(lock(r,5)).append("\n blocker=").append(lock(r,10))
                    .append("\n request_digest=").append(safeDigest(r.getString(15)))
                    .append("\n blocker_digest=").append(safeDigest(r.getString(16))).append('\n');
            }
            if(!b.isEmpty())s.add(Instant.now()+"\n"+b);
        }catch(Exception e){s.note("wait-sampler",e);}
    }
    private static String lock(ResultSet r,int start)throws SQLException{
        StringJoiner j=new StringJoiner("/");
        for(int i=0;i<5;i++)j.add(metadata(r.getString(start+i)));
        return j.toString();
    }
    static String metadata(String v){return v!=null&&v.length()<=128&&v.matches("[A-Za-z0-9_$ ,]+")?v:"[omitted]";}
    static String safeDigest(String v){
        if(v==null||v.isBlank())return "[unavailable]";
        if(v.length()>1600||!v.matches("[A-Za-z0-9_$\u0060?.,()=<>!+*/%|&:\\-\\s]+"))return "[omitted]";
        return v.strip().replaceAll("\\s+"," ").replaceAll("(?<![A-Za-z0-9_$])\\d+(?![A-Za-z0-9_$])","?");
    }
    private static String digest(Connection c,String sql){
        if(sql.length()>8192)return "[omitted]";
        try(PreparedStatement p=c.prepareStatement("SELECT STATEMENT_DIGEST_TEXT(?)")){
            p.setQueryTimeout(2);p.setString(1,sql);
            try(ResultSet r=p.executeQuery()){return r.next()?r.getString(1):null;}
        }catch(SQLException e){return null;}
    }
    private static final Pattern SECTION=Pattern.compile("^\\*\\*\\* \\((\\d+)\\) (TRANSACTION:|HOLDS THE LOCK\\(S\\):|WAITING FOR THIS LOCK TO BE GRANTED:)$");
    private static final Pattern VICTIM=Pattern.compile("^\\*\\*\\* WE ROLL BACK TRANSACTION \\((\\d+)\\)$");
    private static final Pattern TRX=Pattern.compile("^TRANSACTION (\\d+), ACTIVE (\\d+) sec.*$");
    private static final Pattern THREAD=Pattern.compile("^MySQL thread id (\\d+),.*$");
    private static final Pattern RECORD=Pattern.compile("^RECORD LOCKS space id (\\d+) page no (\\d+) n bits \\d+ index ([A-Za-z0-9_$]+) of table \u0060([A-Za-z0-9_$]+)\u0060\\.\u0060([A-Za-z0-9_$]+)\u0060 trx id (\\d+) lock_mode ([A-Za-z0-9 ,]+)$");
    private static final Pattern TABLE=Pattern.compile("^TABLE LOCK table \u0060([A-Za-z0-9_$]+)\u0060\\.\u0060([A-Za-z0-9_$]+)\u0060 trx id (\\d+) lock mode ([A-Za-z0-9 ,]+)$");
    private static final Pattern SQL_START=Pattern.compile("(?i)^(SELECT|UPDATE|INSERT|DELETE|REPLACE|WITH)\\b.*");

    static String graph(String raw,String schema,java.util.function.Function<String,String> normalizer){
        if(raw==null)return "";
        StringBuilder out=new StringBuilder(),sql=new StringBuilder();
        boolean inside=false,reading=false;
        for(String line0:raw.split("\\R")){
            String line=line0.strip();
            if(!inside){if(line.equals("LATEST DETECTED DEADLOCK")){inside=true;out.append(line).append('\n');}continue;}
            if(line.equals("TRANSACTIONS")||line.equals("FILE I/O")||line.equals("SEMAPHORES"))break;
            if(line.startsWith("***")||line.startsWith("RECORD LOCKS")||line.startsWith("TABLE LOCK")){
                flush(out,sql,normalizer);reading=false;
            }
            var section=SECTION.matcher(line);var victim=VICTIM.matcher(line);var trx=TRX.matcher(line);
            var thread=THREAD.matcher(line);var record=RECORD.matcher(line);var table=TABLE.matcher(line);
            if(section.matches())out.append(line).append('\n');
            else if(victim.matches()){out.append(line).append('\n');break;}
            else if(trx.matches())out.append("TRANSACTION ").append(trx.group(1)).append(", ACTIVE ").append(trx.group(2)).append(" sec\n");
            else if(thread.matches()){out.append("MySQL thread id ").append(thread.group(1)).append('\n');reading=false;}
            else if(record.matches()&&schema.equals(record.group(4)))out.append("RECORD LOCKS space=").append(record.group(1))
                .append(" page=").append(record.group(2)).append(" index=").append(record.group(3))
                .append(" table=").append(record.group(5)).append(" trx=").append(record.group(6)).append(" mode=").append(record.group(7)).append('\n');
            else if(table.matches()&&schema.equals(table.group(1)))out.append("TABLE LOCK table=").append(table.group(2))
                .append(" trx=").append(table.group(3)).append(" mode=").append(table.group(4)).append('\n');
            else if(SQL_START.matcher(line).matches()&&!reading){reading=true;sql.append(line);}
            else if(reading&&sql.length()<8192&&!line.isEmpty())sql.append(' ').append(line);
            if(out.length()>24000)break;
        }
        flush(out,sql,normalizer);return out.toString();
    }
    private static void flush(StringBuilder out,StringBuilder sql,java.util.function.Function<String,String> normalizer){
        if(!sql.isEmpty()){out.append("statement_digest=").append(safeDigest(normalizer.apply(sql.toString()))).append('\n');sql.setLength(0);}
    }

    private Evidence capture(Session s,String kind,Throwable failure)throws java.io.IOException{
        long after=-1,timeoutAfter=-1;String g="";
        try(Connection c=connect()){
            after=counter(c);
            timeoutAfter=metric(c,"lock_timeouts");
            if(s.baseline>=0&&after>s.baseline){
                try(Statement q=statement(c);ResultSet r=q.executeQuery("SHOW ENGINE INNODB STATUS")){
                    g=graph(r.next()?r.getString("Status"):null,mysql.getDatabaseName(),sql->digest(c,sql));
                }
            }
        }catch(Exception e){s.note("snapshot",e);}
        boolean fresh=s.baseline>=0&&after>s.baseline;
        String report="kind="+kind+"\ntest="+s.suite+"."+s.method+"\ncollected_utc="+Instant.now()
                +"\nrun_id="+metadata(System.getenv("GITHUB_RUN_ID"))+"\ncommit="+metadata(System.getenv("GITHUB_SHA"))
                +"\ninnodb_deadlocks_before="+s.baseline+"\ninnodb_deadlocks_after="+after
                +"\ninnodb_lock_timeouts_before="+s.timeoutBaseline+"\ninnodb_lock_timeouts_after="+timeoutAfter
                +"\nnew_deadlock="+fresh+"\nmysql_error_codes="+codes(failure)
                +"\n\nLATEST GRAPH (last detected only)\n"+(g.isEmpty()?"[no new graph or unavailable]\n":g)
                +"\nLIVE WAIT SAMPLES (may be empty after victim rollback)\n"+s.samples()
                +"\nCOLLECTOR LIMITATIONS / ERRORS\n"+s.notes();
        Path dir=Path.of("target","mysql-lock-diagnostics",s.suite);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(s.method+"-"+kind+".txt"),report,StandardCharsets.UTF_8);
        return new Evidence(fresh,g);
    }
    static boolean hasCode(Throwable t,int code){return codes(t).contains(code);}
    private static Set<Integer> codes(Throwable t){
        Set<Integer> result=new TreeSet<>();
        Set<Throwable> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue=new ArrayDeque<>();if(t!=null)queue.add(t);
        while(!queue.isEmpty()&&seen.size()<100){
            Throwable x=queue.removeFirst();if(!seen.add(x))continue;
            if(x instanceof SQLException e){if(e.getErrorCode()!=0)result.add(e.getErrorCode());if(e.getNextException()!=null)queue.add(e.getNextException());}
            if(x.getCause()!=null)queue.add(x.getCause());
            for(Throwable e:x.getSuppressed())queue.add(e);
        }
        return result;
    }
    private record Evidence(boolean newDeadlock,String graph){}
    private static final class Session{
        final String suite,method;final Deque<String> waits=new ArrayDeque<>();final Set<String> errors=new LinkedHashSet<>();
        long baseline=-1,timeoutBaseline=-1;boolean expectedDeadlock;Throwable failure;ScheduledExecutorService executor;
        Session(String suite,String method){this.suite=suite;this.method=method;}
        synchronized void add(String sample){if(waits.size()>=12)waits.removeFirst();waits.addLast(sample);}
        synchronized String samples(){return waits.isEmpty()?"[none]\n":String.join("\n",waits);}
        synchronized void note(String phase,Throwable e){if(errors.size()<16)errors.add(phase+": "+e.getClass().getSimpleName()+" sqlstate="+(e instanceof SQLException sql?metadata(sql.getSQLState()):"[none]")+" codes="+codes(e));}
        synchronized String notes(){return errors.isEmpty()?"[none]\n":String.join("\n",errors)+"\n";}
    }
}
