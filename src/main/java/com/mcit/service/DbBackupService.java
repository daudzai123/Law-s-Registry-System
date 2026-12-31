package com.mcit.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mcit.dto.BackupDTO;
import com.mcit.entity.BackupDB;
import com.mcit.exception.ResourceNotFoundException;
import com.mcit.repo.DbBackupRepository;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import java.util.zip.*;

@Service
public class DbBackupService {
  private static final String VERSION="2", MANIFEST="manifest.json";
  private static final int BACKUPS_TO_KEEP = 3;
  private static final ObjectMapper JSON=new ObjectMapper();
  private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(DbBackupService.class);
  private final DbBackupRepository repository; private final BackupProcessRunner runner;
  private final CurrentUserInfoService user; private final FileStorageService storage;
  private final Object lock=new Object();
  private final RestoreProgressService progress;
  @org.springframework.beans.factory.annotation.Autowired private com.mcit.security.AuthSessions authSessions;
  private final Map<String,DownloadTicket> downloadTickets=new ConcurrentHashMap<>();
  @Value("$"+"{spring.datasource.username}") private String username;
  @Value("$"+"{spring.datasource.url}") private String datasourceUrl;
  @Value("$"+"{pgdump.address}") private String pgdump;
  @Value("$"+"{pgrestore.address}") private String pgrestore;
  @Value("$"+"{backup.path}") private String backupPath;
  @Value("$"+"{backup.application-version:unknown}") private String appVersion;
  public DbBackupService(DbBackupRepository r,CurrentUserInfoService u,FileStorageService s,BackupProcessRunner p){this(r,u,s,p,new RestoreProgressService());}
  @org.springframework.beans.factory.annotation.Autowired
  public DbBackupService(DbBackupRepository r,CurrentUserInfoService u,FileStorageService s,BackupProcessRunner p,RestoreProgressService progress){repository=r;user=u;storage=s;runner=p;this.progress=progress;}
  public List<BackupDTO> getAllBackup(){return repository.findAll().stream().map(b->{BackupDTO d=new BackupDTO();d.setId(b.getId());d.setBackupPath(b.getBackupPath());d.setCreated_at(b.getCreated_at());d.setCreator(b.getCreatername()==null?null:b.getCreatername().getId());return d;}).toList();}
  public String deleteBackup(Long id){synchronized(lock){BackupDB b=repository.findById(id).orElseThrow(()->new ResourceNotFoundException("Backup not found."));try{Files.deleteIfExists(file(b.getBackupPath()));repository.delete(b);return "Backup deleted successfully.";}catch(IOException e){throw new IllegalStateException("Backup is locked or could not be deleted.",e);}}}
  public void downloadSql(HttpServletResponse response,String name)throws IOException{streamDownload(response,file(name));}
  public synchronized String createDownloadTicket(String name, UUID sessionId) {
    Path backup = file(name);
    if (!Files.isRegularFile(backup)) {
      throw new ResourceNotFoundException("Backup file not found on this server.");
    }
    Instant now = Instant.now();
    downloadTickets.entrySet().removeIf(entry -> !entry.getValue().expiresAt().isAfter(now));
    if (downloadTickets.size() >= 1024) throw new com.mcit.security.AuthAbuseGuard.Throttled(60);
    String ticket = UUID.randomUUID().toString();
    downloadTickets.put(ticket, new DownloadTicket(backup.getFileName().toString(),
        sessionId, now.plus(Duration.ofMinutes(10))));
    return ticket;
  }

  public void downloadWithTicket(HttpServletResponse response, String ticket, UUID sessionId) throws IOException {
    DownloadTicket value = downloadTickets.get(ticket);
    if (value == null || !value.sessionId().equals(sessionId) || !value.expiresAt().isAfter(Instant.now())
        || !downloadTickets.remove(ticket, value)) {
      response.sendError(404, "Download ticket is invalid or expired.");
      return;
    }
    streamDownload(response, file(value.fileName()));
  }
  private void streamDownload(HttpServletResponse response,Path f)throws IOException{if(!Files.isRegularFile(f)){response.sendError(404,"Backup file not found.");return;}response.setHeader("Cache-Control","no-store");response.setContentType("application/zip");response.setContentLengthLong(Files.size(f));response.setHeader("Content-Disposition","attachment; filename=\""+f.getFileName()+"\"");response.setHeader("X-Content-Type-Options","nosniff");try(InputStream in=Files.newInputStream(f);OutputStream out=response.getOutputStream()){in.transferTo(out);}}
  public BackupDB generateBackup() throws IOException, InterruptedException {
    synchronized (lock) {
      BackupDB backup = generateBackup("law-mis-backup");
      try {
        pruneOldBackups(backup);
      } catch (IOException | RuntimeException failure) {
        LOG.warn("Backup {} was saved, but retention cleanup failed. The next backup will retry.",
            backup.getId(), failure);
      }
      return backup;
    }
  }

  private void pruneOldBackups(BackupDB newBackup) throws IOException {
    List<BackupDB> backups = repository.findAll().stream()
        .filter(backup -> !Objects.equals(backup.getId(), newBackup.getId()))
        .sorted(Comparator.comparing(BackupDB::getCreated_at,
            Comparator.nullsFirst(Comparator.naturalOrder())).thenComparing(BackupDB::getId))
        .toList();

    int excess = backups.size() - (BACKUPS_TO_KEEP - 1);
    for (int index = 0; index < excess; index++) {
      BackupDB oldest = backups.get(index);
      Files.deleteIfExists(file(oldest.getBackupPath()));
      repository.delete(oldest);
    }
  }
  public BackupDB generateBackup(String prefix)throws IOException,InterruptedException{synchronized(lock){String id=UUID.randomUUID().toString();Path dir=Paths.get(backupPath).toAbsolutePath().normalize();Files.createDirectories(dir);Path dump=Files.createTempFile(dir,"."+id+"-", ".dump"),part=dir.resolve("."+prefix+"-"+id+".zip.part"),result=dir.resolve(prefix+"-"+id+".zip");try{Path root=storage.getLawAttachmentPath().getParent();if(!Files.isDirectory(root))throw new IOException("Attachment directory is unavailable.");progress.update("CHECKING_REFERENCES",null,0,0);List<String> missing=storage.findMissingLawAttachmentFiles(root,storage.getLawAttachmentRecordCount());if(!missing.isEmpty())LOG.warn("Backup includes {} missing attachment references; available files and all database records will be saved.",missing.size());dumpDatabase(dump);progress.update("CHECKSUM_BACKUP",null,0,0);Manifest m=manifest(id,dump,root);m.missingReferencedAttachments.addAll(missing);try(ZipOutputStream z=new ZipOutputStream(Files.newOutputStream(part))){put(z,MANIFEST,JSON.writeValueAsBytes(m));writeBackupFiles(z,dump,root,m);}progress.update("SAVING_BACKUP",null,0,0);Files.move(part,result,StandardCopyOption.ATOMIC_MOVE);BackupDB b=new BackupDB();b.setBackupPath(result.getFileName().toString());b.setCreated_at(LocalDateTime.now());b.setCreatername(user.getCurrentUser());return repository.save(b);}catch(UncheckedIOException e){throw e.getCause();}catch(IOException|InterruptedException|RuntimeException e){Files.deleteIfExists(part);Files.deleteIfExists(result);throw e;}finally{Files.deleteIfExists(dump);}}}
  public String restoreDB(String name)throws IOException,InterruptedException{synchronized(lock){Path p=file(name);if(!name.endsWith(".zip"))throw new IOException("Legacy database-only backup rejected; create a complete v2 backup.");Path stage=stage(p);try{validate(stage);validateRestoreCatalog(stage);progress.update("SAFETY_BACKUP",null,0,0);BackupDB safety=generateBackup("pre-restore");try{return restoreStaged(stage);}catch(Exception failure){try{progress.update("ROLLING_BACK",null,0,0);restorePackage(file(safety.getBackupPath()));}catch(Exception rollback){failure.addSuppressed(rollback);}throwFailure(failure);return null;}}finally{deleteTree(stage);}}}
  public String restoreUpload(MultipartFile backup)throws IOException,InterruptedException {
    if(backup==null||backup.isEmpty())throw new IllegalArgumentException("Select a complete backup package.");
    synchronized(lock){
      Path staged=null;
      try {
        try(InputStream in=backup.getInputStream()){staged=stage(in,backup.getSize());}
        validate(staged);
        validateRestoreCatalog(staged);
        progress.update("SAFETY_BACKUP",null,0,0);BackupDB safety=generateBackup("pre-restore");
        try{return restoreStaged(staged);}catch(Exception failure){
          try{progress.update("ROLLING_BACK",null,0,0);restorePackage(file(safety.getBackupPath()));}catch(Exception rollback){failure.addSuppressed(rollback);}
          throwFailure(failure);return null;
        }
      } finally {
        deleteTree(staged);
      }
    }
  }
  private String restorePackage(Path p)throws IOException,InterruptedException{Path stage=stage(p);try{validate(stage);validateRestoreCatalog(stage);return restoreStaged(stage);}finally{deleteTree(stage);}}
  /** Legacy two-file API is intentionally disabled to prevent mismatched restores. */
  @Deprecated public String restoreUpload(MultipartFile database, MultipartFile attachments){throw new IllegalArgumentException("Upload one complete backup package containing database and attachments.");}
  private void validateRestoreCatalog(Path s)throws IOException,InterruptedException {
    Path dump=s.resolve("database/lawmis.dump");
    progress.update("CHECKING_DATABASE",null,0,0);
    Path catalog=Files.createTempFile(s,"restore-catalog-",".txt");
    try {
      runner.run(List.of(pgrestore,"--list","--file",catalog.toString(),dump.toString()));
      try (Stream<String> entries=Files.lines(catalog)) {
        if (entries.anyMatch(DbBackupService::isAuthSchemaEntry)) {
          throw new IOException("Backup contains the authentication schema. Use a LawMIS business backup.");
        }
      }
    } finally {
      Files.deleteIfExists(catalog);
    }
  }
  private String restoreStaged(Path s)throws IOException,InterruptedException {
    Path dump=s.resolve("database/lawmis.dump");
    Manifest manifest=JSON.readValue(Files.readAllBytes(s.resolve(MANIFEST)),Manifest.class);
    Set<String> missing=new LinkedHashSet<>(validate(s));
    progress.update("RESTORING_DATABASE",null,0,0);
    if (authSessions != null) authSessions.revokeAll();
    try {
      runner.run(command(pgrestore,"--exclude-schema=lawmis_auth","--clean","--if-exists","--exit-on-error","--single-transaction",dump.toString()));
    } finally {
      if (authSessions != null) authSessions.revokeAll();
    }
    progress.update("CHECKING_REFERENCES",null,0,0);
    missing.addAll(storage.findMissingLawAttachmentFiles(s.resolve("attachments"),manifest.lawAttachmentRecordCount));
    progress.update("ACTIVATING_FILES",null,0,0);
    swap(s.resolve("attachments"));
    if(missing.isEmpty())return "Restore completed successfully (database and available attachments verified).";
    LOG.warn("Restore completed with {} missing attachment references: {}",missing.size(),missing);
    return "Restore completed with warnings. All database records and available attachments were restored. "
        +missing.size()+" attachment(s) are missing; their law records were preserved. Missing files: "
        +String.join(", ",missing.stream().limit(10).toList())
        +(missing.size()>10?" (see server log for the full list).":".");
  }
  static boolean isAuthSchemaEntry(String entry) {
    return entry.matches("^\\d+;\\s+\\d+\\s+\\d+\\s+.*\\slawmis_auth(?:\\s|$).*");
  }
  private void throwFailure(Exception e)throws IOException,InterruptedException{if(e instanceof IOException i)throw i;if(e instanceof InterruptedException i)throw i;if(e instanceof RuntimeException r)throw r;throw new IOException("Restore failed",e);}
  private Path stage(Path p)throws IOException {
    if(!Files.isRegularFile(p))throw new ResourceNotFoundException("Backup package not found.");
    long size=Files.size(p);
    try(InputStream in=Files.newInputStream(p)){return stage(in,size);}
  }
  private Path stage(InputStream archive,long size)throws IOException {
    Path live=storage.getLawAttachmentPath().getParent();
    Path staged=Files.createTempDirectory(live.getParent(),".lawmis-restore-");
    progress.update("EXTRACTING",0,0,size);
    try(InputStream input=new FilterInputStream(archive) {
      long count=0;int lastPercent=-1;
      private void report(int n){if(n>0){count+=n;int percent=(int)Math.min(100,100.0*count/Math.max(1,size));if(percent!=lastPercent){lastPercent=percent;progress.update("EXTRACTING",percent,count,size);}}}
      @Override public int read()throws IOException{int value=in.read();report(value<0?0:1);return value;}
      @Override public int read(byte[] b,int off,int len)throws IOException{int n=in.read(b,off,len);report(n);return n;}
    }; ZipInputStream zip=new ZipInputStream(new BufferedInputStream(input))) {
      ZipEntry entry;
      while((entry=zip.getNextEntry())!=null){
        if(entry.isDirectory())continue;
        String name=entry.getName();
        if(name.startsWith("/")||name.matches("^[A-Za-z]:.*")||name.contains("..")||name.contains("\0"))throw new IOException("Unsafe backup path: "+name);
        Path target=staged.resolve(name).normalize();
        if(!target.startsWith(staged))throw new IOException("Unsafe backup path: "+name);
        Files.createDirectories(target.getParent());
        try(OutputStream output=Files.newOutputStream(target)){zip.transferTo(output);}
      }
      Files.createDirectories(staged.resolve("attachments"));
      progress.update("EXTRACTING",100,size,size);
      return staged;
    } catch(Exception e) {deleteTree(staged);if(e instanceof IOException io)throw io;throw new IOException("Corrupt backup archive",e);}
  }
  private List<String> validate(Path s)throws IOException {
    Path mf=s.resolve(MANIFEST),dump=s.resolve("database/lawmis.dump");
    if(!Files.isRegularFile(mf)||!Files.isRegularFile(dump))throw new IOException("This is not a complete Law-MIS backup package. Select law-mis-backup-*.zip, not an attachments-only ZIP.");
    Manifest m;
    try{m=JSON.readValue(Files.readAllBytes(mf),Manifest.class);}catch(Exception e){throw new IOException("Invalid backup manifest.",e);}
    if(!VERSION.equals(m.backupVersion)||m.backupId==null||m.databaseBackupSha256==null||!m.databaseBackupSha256.equals(sha256(dump)))throw new IOException("Backup manifest or database checksum is invalid.");
    if(m.attachments==null||m.attachmentCount!=m.attachments.size())throw new IOException("Attachment count does not match manifest.");
    Path root=s.resolve("attachments").normalize();
    List<String> missing=new ArrayList<>();
    Set<String> paths=new HashSet<>();
    long declaredBytes=0,presentCount=0,checked=0;
    progress.update("VERIFYING_FILES",0,0,m.attachments.size());
    for(Attachment a:m.attachments){
      progress.update("VERIFYING_FILES",(int)(100*checked/Math.max(1,m.attachments.size())),checked,m.attachments.size());
      checked++;
      if(a==null||a.relativePath==null||a.sha256==null||a.size<0)throw new IOException("Invalid attachment manifest entry.");
      String relative=a.relativePath.replace('\\','/');
      Path f=root.resolve(relative).normalize();
      if(relative.matches("^[A-Za-z]:.*")||!f.startsWith(root)||!paths.add(f.toString()))throw new IOException("Unsafe or duplicate attachment path: "+relative);
      declaredBytes=Math.addExact(declaredBytes,a.size);
      if(!Files.exists(f)){missing.add(relative);continue;}
      if(!Files.isRegularFile(f)||Files.size(f)!=a.size||!a.sha256.equalsIgnoreCase(sha256(f)))throw new IOException("Attachment checksum failed: "+relative);
      presentCount++;
    }
    try(Stream<Path> p=Files.walk(root)){if(p.filter(Files::isRegularFile).count()!=presentCount)throw new IOException("Unexpected attachment files not listed in manifest.");}
    if(declaredBytes!=m.totalAttachmentBytes)throw new IOException("Attachment size does not match manifest.");
    progress.update("VERIFYING_FILES",100,checked,m.attachments.size());
    return missing;
  }
  private void swap(Path staged)throws IOException {
    Path live=storage.getLawAttachmentPath().getParent(),parent=live.getParent();
    Path incoming=parent.resolve(live.getFileName()+".restore-"+UUID.randomUUID());
    Path old=parent.resolve(live.getFileName()+".before-restore-"+UUID.randomUUID());
    Files.move(staged,incoming,StandardCopyOption.ATOMIC_MOVE);
    try {
      if(Files.exists(live))Files.move(live,old,StandardCopyOption.ATOMIC_MOVE);
      Files.move(incoming,live,StandardCopyOption.ATOMIC_MOVE);
      storage.refreshLocations();
    } catch(Exception failure) {
      try {
        if(Files.exists(old)){
          if(Files.exists(live))deleteTree(live);
          Files.move(old,live,StandardCopyOption.ATOMIC_MOVE);
          storage.refreshLocations();
        }
        deleteTree(incoming);
      } catch(Exception rollback){failure.addSuppressed(rollback);}
      if(failure instanceof IOException e)throw e;
      throw new IOException("Attachment directory activation failed",failure);
    }
    // Activation has succeeded: cleanup failure must not initiate a database rollback.
    try{deleteTree(old);}catch(Exception cleanup){LOG.warn("Restore succeeded; previous attachments retained at {} for cleanup.",old,cleanup);}
  }
  private Manifest manifest(String id,Path dump,Path root)throws IOException{Manifest m=new Manifest();m.backupId=id;m.backupVersion=VERSION;m.application="Law-MIS";m.applicationVersion=appVersion;m.createdAt=OffsetDateTime.now(ZoneOffset.UTC).toString();m.databaseType="PostgreSQL";m.databaseBackupFormat="custom";m.databaseBackupFile="database/lawmis.dump";m.databaseBackupSha256=sha256(dump);m.attachmentRoot="attachments";m.lawAttachmentRecordCount=storage.getLawAttachmentRecordCount();try(Stream<Path> p=Files.walk(root)){p.filter(Files::isRegularFile).forEach(f->{try{Attachment a=new Attachment();a.relativePath=root.relativize(f).toString().replace('\\','/');a.size=Files.size(f);a.sha256=sha256(f);m.attachments.add(a);m.totalAttachmentBytes+=a.size;}catch(IOException e){throw new UncheckedIOException(e);}});}m.attachmentCount=m.attachments.size();return m;}
  private void put(ZipOutputStream z,String n,byte[] d)throws IOException{z.putNextEntry(new ZipEntry(n));z.write(d);z.closeEntry();}
  private void dumpDatabase(Path dump) throws IOException, InterruptedException {
    List<String> command = command(pgdump, "-Fc", "-b", "--exclude-schema=lawmis_auth", "-f", dump.toString());
    if (!progress.isTracking()) {
      runner.run(command);
      return;
    }

    long estimatedSize = previousDumpSize();
    progress.update("DUMPING_DATABASE", null, 0, estimatedSize);
    runner.run(command, () -> {
      try {
        long written = Files.size(dump);
        Integer percent = estimatedSize <= 0 ? null : (int) Math.min(99, written * 100.0 / estimatedSize);
        progress.update("DUMPING_DATABASE", percent, written, estimatedSize);
      } catch (IOException failure) {
        LOG.debug("Could not read database dump size for progress reporting.", failure);
      }
    });
  }

  private long previousDumpSize() {
    try {
      for (BackupDB backup : repository.findAll().stream()
          .sorted(Comparator.comparing(BackupDB::getId).reversed()).toList()) {
        Path archive = file(backup.getBackupPath());
        if (!backup.getBackupPath().endsWith(".zip") || !Files.isRegularFile(archive)) continue;
        try (ZipFile zip = new ZipFile(archive.toFile())) {
          ZipEntry dump = zip.getEntry("database/lawmis.dump");
          if (dump != null && dump.getSize() > 0) return dump.getSize();
        } catch (IOException failure) {
          LOG.debug("Could not read previous backup size from {}.", archive, failure);
        }
      }
    } catch (RuntimeException failure) {
      LOG.debug("Could not estimate the next database dump size.", failure);
    }
    return 0;
  }

  private void writeBackupFiles(ZipOutputStream zip, Path dump, Path root, Manifest manifest) throws IOException {
    long total = Files.size(dump) + manifest.totalAttachmentBytes;
    progress.update("PACKAGING_BACKUP", 0, 0, total);
    byte[] buffer = new byte[1024 * 1024];
    long completed = writeBackupFile(zip, "database/lawmis.dump", dump, buffer, 0, total);
    for (Attachment attachment : manifest.attachments) {
      completed = writeBackupFile(zip, "attachments/" + attachment.relativePath,
          root.resolve(attachment.relativePath), buffer, completed, total);
    }
  }

  private long writeBackupFile(ZipOutputStream zip, String name, Path path, byte[] buffer,
      long completed, long total) throws IOException {
    zip.putNextEntry(new ZipEntry(name));
    try (InputStream input = Files.newInputStream(path)) {
      for (int read; (read = input.read(buffer)) != -1;) {
        zip.write(buffer, 0, read);
        completed += read;
        int percent = (int) Math.min(100, completed * 100.0 / Math.max(1, total));
        progress.update("PACKAGING_BACKUP", percent, completed, total);
      }
    }
    zip.closeEntry();
    return completed;
  }

  private String sha256(Path p)throws IOException{try(InputStream in=Files.newInputStream(p)){return sha256(in);}}private String sha256(InputStream in)throws IOException{try{MessageDigest d=MessageDigest.getInstance("SHA-256");byte[] b=new byte[1024*1024];int n;while((n=in.read(b))!=-1)d.update(b,0,n);return HexFormat.of().formatHex(d.digest());}catch(Exception e){throw new IOException("SHA-256 unavailable",e);}}
  private Path file(String n) {
    if (n == null || n.isBlank() || n.chars().anyMatch(Character::isISOControl)
        || n.contains("..") || n.contains("/") || n.contains("\\") || n.contains("%2f"))
      throw new IllegalArgumentException("Invalid backup filename.");
    Path root = Paths.get(backupPath).toAbsolutePath().normalize();
    Path path = root.resolve(n).normalize();
    if (!root.equals(path.getParent()) || Path.of(n).getRoot() != null)
      throw new IllegalArgumentException("Invalid backup filename.");
    return path;
  }

  private List<String> command(String e,String...a){URI u=URI.create(datasourceUrl.substring(6));List<String> c=new ArrayList<>(List.of(e,"--no-password","-h",u.getHost(),"-p",String.valueOf(u.getPort()<0?5432:u.getPort()),"-U",username,"-d",u.getPath().substring(1)));c.addAll(List.of(a));return c;}private void deleteTree(Path r)throws IOException{if(r==null||!Files.exists(r))return;try(Stream<Path> p=Files.walk(r)){p.sorted(Comparator.reverseOrder()).forEach(x->{try{Files.deleteIfExists(x);}catch(IOException e){throw new UncheckedIOException(e);}});}}
  public static class Manifest{public String backupId,application,backupVersion,createdAt,databaseType,databaseBackupFormat,databaseBackupFile,databaseBackupSha256,attachmentRoot,applicationVersion;public long attachmentCount,totalAttachmentBytes,lawAttachmentRecordCount;public List<Attachment> attachments=new ArrayList<>();public List<String> missingReferencedAttachments=new ArrayList<>();}public static class Attachment{public String relativePath,sha256;public long size;}
  private record DownloadTicket(String fileName, UUID sessionId, Instant expiresAt) {}
}
