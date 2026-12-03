package app.gtdial.lab;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.util.AtomicFile;
import app.chasovoy.neodiag.NeoOrdinaryDialPackage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** Stores the verified native result of compiling a saved project revision. */
final class NeoProjectArtifactStore {
    private static final int FORMAT = 1;
    private static final int MAX_BIN = 720896;
    private static final int MAX_PREVIEW = 1024 * 1024;
    private final Context context;
    private final File root;

    static final class Artifact {
        final NeoOrdinaryDialPackage face;
        final byte[] bytes, previewPng;
        final int photoBlockSize;

        Artifact(NeoOrdinaryDialPackage face, byte[] bytes, byte[] previewPng,int photoBlockSize) {
            this.face=face;
            this.bytes=bytes;
            this.previewPng=previewPng;
            this.photoBlockSize=photoBlockSize;
        }
    }

    NeoProjectArtifactStore(Context context) {
        this.context=context.getApplicationContext();
        root=new File(context.getNoBackupFilesDir(),"neo-compiled-projects");
    }

    Artifact prepare(DialProjectRepository.Revision revision) throws Exception {
        try{
            Artifact existing=find(revision.project);
            if(existing!=null)return existing;
        }catch(IOException damaged){
            // Replace a damaged cache entry only after a successful fresh compilation.
        }
        NeoProjectCompiler.Result compiled=NeoProjectCompiler.compile(context,revision);
        byte[] bytes=compiled.bytes, preview=compiled.previewPng;
        if(bytes.length<16||bytes.length>MAX_BIN||preview.length<1||preview.length>MAX_PREVIEW)
            throw new IOException("Пакет Watch Neo превышает допустимый размер");
        if(!root.isDirectory()&&!root.mkdirs()&&!root.isDirectory())throw new IOException("Хранилище Watch Neo недоступно");
        DialProject project=revision.project;
        AtomicFile target=file(project.id,project.revision);
        FileOutputStream output=target.startWrite();
        try {
            DataOutputStream out=new DataOutputStream(new BufferedOutputStream(output));
            out.writeInt(FORMAT);
            out.writeUTF(NeoOrdinaryDialPackage.ORIGINAL_SHA256);
            out.writeUTF(project.id);
            out.writeInt(project.revision);
            out.writeUTF(project.name);
            out.writeUTF(projectHash(project));
            out.writeUTF(DialImageNormalizer.hash(bytes));
            out.writeUTF(DialImageNormalizer.hash(preview));
            out.writeInt(compiled.photoBlockSize);
            out.writeInt(NeoOrdinaryDialPackage.transferCrc(bytes));
            out.writeInt(bytes.length);
            out.write(bytes);
            out.writeInt(preview.length);
            out.write(preview);
            out.flush();
            output.getFD().sync();
            target.finishWrite(output);
        }catch(Exception|Error e){
            target.failWrite(output);
            throw e;
        }
        Artifact saved=find(project);
        if(saved==null)throw new IOException("Сборка Watch Neo не сохранилась");
        return saved;
    }

    Artifact find(DialProject project) throws Exception {
        try{return read(project.id,project.revision,projectHash(project));}
        catch(java.io.FileNotFoundException missing){return null;}
    }

    Artifact loadForInstall(String id,int revision,String sha) throws Exception {
        DialProject current=new DialProjectRepository(context).latestMetadata(id).project;
        if(current.revision!=revision)throw new IOException("Проект изменился. Подготовьте новую ревизию");
        Artifact artifact=find(current);
        if(artifact==null||!artifact.face.sha256.equals(sha))throw new IOException("Сборка проекта Watch Neo недоступна");
        return artifact;
    }

    Artifact loadReceipt(String id,String revision,String sha) throws IOException {
        if(!revision.matches("r[1-9][0-9]{0,9}"))throw new IOException("Ревизия Watch Neo недействительна");
        final int number;
        try{number=Integer.parseInt(revision.substring(1));}
        catch(NumberFormatException e){throw new IOException("Ревизия Watch Neo недействительна",e);}
        Artifact artifact=read(id,number,null);
        if(!artifact.face.sha256.equals(sha))throw new IOException("Сборка Watch Neo изменилась");
        return artifact;
    }

    private Artifact read(String id,int revision,String expectedProject) throws IOException {
        try(DataInputStream in=new DataInputStream(new BufferedInputStream(file(id,revision).openRead()))){
            if(in.readInt()!=FORMAT||!NeoOrdinaryDialPackage.ORIGINAL_SHA256.equals(in.readUTF())
                    ||!id.equals(in.readUTF())||in.readInt()!=revision)throw new IOException("Формат сборки Watch Neo не совпадает");
            String title=in.readUTF(), project=in.readUTF(), sha=in.readUTF(), previewSha=in.readUTF();
            int photoBlockSize=in.readInt(), crc=in.readInt();
            if((photoBlockSize!=1&&photoBlockSize!=2&&photoBlockSize!=4&&photoBlockSize!=8)
                    ||!project.matches("[0-9a-f]{64}")||(expectedProject!=null&&!expectedProject.equals(project)))
                throw new IOException("Ревизия сборки Watch Neo изменилась");
            byte[] bytes=readBounded(in,MAX_BIN), preview=readBounded(in,MAX_PREVIEW);
            if(in.read()!=-1||bytes.length<16||bytes[0]!=0x23||bytes[1]!=1
                    ||!sha.equals(DialImageNormalizer.hash(bytes))||!previewSha.equals(DialImageNormalizer.hash(preview))
                    ||crc!=NeoOrdinaryDialPackage.transferCrc(bytes))throw new IOException("Сборка Watch Neo повреждена");
            BitmapFactory.Options options=new BitmapFactory.Options();
            options.inJustDecodeBounds=true;
            BitmapFactory.decodeByteArray(preview,0,preview.length,options);
            if(options.outWidth!=466||options.outHeight!=466||!"image/png".equals(options.outMimeType))
                throw new IOException("Предпросмотр Watch Neo повреждён");
            return new Artifact(NeoOrdinaryDialPackage.localProject(id,revision,title,bytes.length,sha),bytes,preview,photoBlockSize);
        }catch(IllegalArgumentException e){throw new IOException("Сборка Watch Neo повреждена",e);}
    }

    private AtomicFile file(String id,int revision) throws IOException {
        if(id==null||!id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")||revision<1)
            throw new IOException("Неверный идентификатор проекта Watch Neo");
        return new AtomicFile(new File(root,id+"-"+revision+".bin"));
    }

    private static byte[] readBounded(DataInputStream in,int max) throws IOException {
        int length=in.readInt();
        if(length<1||length>max)throw new IOException("Неверная длина сборки Watch Neo");
        byte[] result=new byte[length];
        in.readFully(result);
        return result;
    }

    private static String projectHash(DialProject project) throws org.json.JSONException {
        return DialImageNormalizer.hash(project.toJson().toString().getBytes(StandardCharsets.UTF_8));
    }
}
