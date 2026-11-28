package fr.taczoperations.worldgen;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;

/** Server-local immutable imported terrain. Source entities and inventories are deliberately excluded. */
public enum ImportedRaidMap {
    ARMYBASE("armybase",98304,672,704,40),
    CORDON("cordon",131072,1024,1792,40),
    MOSSLORN("mosslorn",229376,1216,752,45);
    public final String key;
    public final int origin,width,depth,minutes;
    ImportedRaidMap(String key,int origin,int width,int depth,int minutes){
        this.key=key;this.origin=origin;this.width=width;this.depth=depth;this.minutes=minutes;
    }
    private record Anchor(int x,int y,int z){
        ForestPlan.Point point(){return new ForestPlan.Point(x,z);}
    }
    private record Data(ZipFile zip,BlockState[] palette,List<Anchor> entries,List<Anchor> exits,
                        List<Anchor> guards,List<ForestRaidAnchors.Mark> loot){}
    private volatile Data data;
    private volatile boolean failed;
    private static Anchor anchor(JsonArray a){return new Anchor(a.get(0).getAsInt(),a.get(1).getAsInt(),a.get(2).getAsInt());}
    private boolean contains(Anchor a){return a.x>=8&&a.x<width-8&&a.z>=8&&a.z<depth-8&&a.y>=-60&&a.y<316;}
    private Data get(){
        if(data!=null||failed)return data;
        synchronized(this){
            if(data!=null||failed)return data;
            ZipFile zip=null;
            try{
                var path=Path.of("config","taczoperations","maps",key+".zip");
                zip=new ZipFile(path.toFile());
                var pe=zip.getEntry("palette.txt");var se=zip.getEntry("source.json");
                if(pe==null||se==null||pe.getSize()>4000000||se.getSize()>1000000)throw new IOException("Missing map metadata");
                BlockState[] palette;
                try(var r=new BufferedReader(new InputStreamReader(zip.getInputStream(pe),StandardCharsets.UTF_8))){
                    palette=r.lines().map(ImportedRaidMap::state).toArray(BlockState[]::new);
                }
                if(palette.length<1||palette.length>65535||!palette[0].isAir())throw new IOException("Invalid palette");
                var json=JsonParser.parseString(new String(zip.getInputStream(se).readAllBytes(),StandardCharsets.UTF_8)).getAsJsonObject();
                if(json.get("format").getAsInt()!=1||!json.get("id").getAsString().equals(key)
                    ||json.get("origin").getAsInt()!=origin||json.get("width").getAsInt()!=width
                    ||json.get("depth").getAsInt()!=depth||json.get("palette_count").getAsInt()!=palette.length)
                    throw new IOException("Incorrect map version or dimensions");
                var entries=new ArrayList<Anchor>();
                if(this==MOSSLORN){for(var a:json.getAsJsonArray("entries"))entries.add(anchor(a.getAsJsonArray()));}
                else entries.add(anchor(json.getAsJsonArray("entry")));
                var exits=new ArrayList<Anchor>();for(var a:json.getAsJsonArray("exits"))exits.add(anchor(a.getAsJsonArray()));
                var guards=new ArrayList<Anchor>();for(var a:json.getAsJsonArray("guards"))guards.add(anchor(a.getAsJsonArray()));
                var loot=new ArrayList<ForestRaidAnchors.Mark>();for(var a:json.getAsJsonArray("loot")){
                    var v=a.getAsJsonArray();var p=anchor(v);
                    if(contains(p))loot.add(new ForestRaidAnchors.Mark(p.x,p.y,p.z,Math.clamp(v.get(3).getAsInt(),0,3)));
                }
                if(exits.size()!=(this==MOSSLORN?4:2)||entries.size()!=(this==MOSSLORN?2:1)||entries.stream().anyMatch(a->!contains(a))||exits.stream().anyMatch(a->!contains(a))||guards.size()<5||loot.size()<10)
                    throw new IOException("Missing safe map anchors");
                var checkpoints=new ArrayList<>(entries);checkpoints.addAll(exits);
                for(var a:checkpoints)
                    if(zip.getEntry(chunkName(a.x,a.z))==null)throw new IOException("Missing checkpoint chunk");
                data=new Data(zip,palette,List.copyOf(entries),List.copyOf(exits),guards.stream().filter(this::contains).toList(),List.copyOf(loot));
                com.mojang.logging.LogUtils.getLogger().info("Imported raid {} ready: {} loot anchors, {} guard anchors",key,loot.size(),guards.size());
            }catch(Exception e){
                failed=true;
                if(zip!=null)try{zip.close();}catch(IOException ignored){}
                com.mojang.logging.LogUtils.getLogger().error("Raid map {} unavailable: install its server archive then restart",key,e);
            }
            return data;
        }
    }
    private static BlockState state(String raw){
        int i=raw.indexOf('[');String name=i<0?raw:raw.substring(0,i);
        if(name.equals("minecraft:grass"))name="minecraft:short_grass";
        if(name.equals("minecraft:grass_path"))name="minecraft:dirt_path";
        var id=ResourceLocation.tryParse(name);
        if(id==null||!BuiltInRegistries.BLOCK.containsKey(id))return Blocks.AIR.defaultBlockState();
        BlockState s=BuiltInRegistries.BLOCK.get(id).defaultBlockState();
        if(i>=0&&raw.endsWith("]"))for(String pair:raw.substring(i+1,raw.length()-1).split(",")){
            int eq=pair.indexOf('=');if(eq<1)continue;
            var p=s.getBlock().getStateDefinition().getProperty(pair.substring(0,eq));
            if(p!=null)s=withProperty(s,p,pair.substring(eq+1));
        }
        return s;
    }
    private static <T extends Comparable<T>> BlockState withProperty(BlockState s,Property<T> p,String value){
        return p.getValue(value).map(v->s.setValue(p,v)).orElse(s);
    }
    public boolean available(){return get()!=null;}
    public boolean inside(int x,int z){return x>=origin&&z>=origin&&x<origin+width&&z<origin+depth;}
    public ForestPlan.Point entry(){return entry(0);}
    public ForestPlan.Point entry(int index){var d=get();return d==null?new ForestPlan.Point(8,8):d.entries.get(index).point();}
    public List<ForestPlan.Point> checkpoints(){var d=get();if(d==null)return List.of();var a=new ArrayList<>(d.entries);a.addAll(d.exits);return a.stream().map(Anchor::point).toList();}
    public ForestPlan.Point exit(int i){var d=get();return d==null?new ForestPlan.Point(width-8,depth-8):d.exits.get(i).point();}
    public List<ForestPlan.Point> encounters(){var d=get();return d==null?List.of():d.guards.stream().map(Anchor::point).toList();}
    public List<ForestRaidAnchors.Mark> loot(long seed){
        var d=get();if(d==null)return List.of();
        var result=new ArrayList<>(d.loot);Collections.shuffle(result,new Random(seed));
        return List.copyOf(result.subList(0,Math.max(1,(result.size()*(this==MOSSLORN?100:85))/100)));
    }
    public boolean valid(ForestPlan.Point p){
        if(p.x()<12||p.z()<12||p.x()>=width-12||p.z()>=depth-12)return false;
        var d=get();if(d==null)return false;
        for(var a:checkpoints())
            if(Math.hypot(p.x()-a.x(),p.z()-a.z())<35)return false;
        return true;
    }
    public BlockPos position(ForestPlan.Point p){
        var d=get();int y=64;
        if(d!=null){
            Anchor closest=null;long best=Long.MAX_VALUE;
            var checkpoints=new ArrayList<>(d.entries);checkpoints.addAll(d.exits);
            for(var a:checkpoints)
                if(a.point().equals(p))return new BlockPos(origin+a.x,a.y,origin+a.z);
            for(var a:d.guards){
                long dx=p.x()-a.x,dz=p.z()-a.z,dist=dx*dx+dz*dz;
                if(dist<best){best=dist;closest=a;}
            }
            if(closest!=null)y=closest.y;
        }
        return new BlockPos(origin+p.x(),y,origin+p.z());
    }
    public BlockPos questAnchor(int hash){
        var d=get();
        if(d==null||d.guards.isEmpty())return new BlockPos(origin+8,64,origin+8);
        var a=d.guards.get(Math.floorMod(hash,d.guards.size()));
        return new BlockPos(origin+a.x,a.y,origin+a.z);
    }
    private static String chunkName(int x,int z){return "chunks/"+Math.floorDiv(x,16)+"_"+Math.floorDiv(z,16)+".bin";}
    @FunctionalInterface private interface Run{void accept(int sy,int start,int length,BlockState s);}
    private void readChunk(Data d,int x,int z,Run consumer){
        var e=d.zip.getEntry(chunkName(x,z));if(e==null)return;
        try(var in=new DataInputStream(new BufferedInputStream(d.zip.getInputStream(e)))){
            if(in.readUnsignedShort()!=0x5a50)throw new IOException("Invalid chunk magic");
            int sections=in.readUnsignedByte();if(sections>24)throw new IOException("Invalid section count");
            for(int section=0;section<sections;section++){
                int sy=in.readByte(),runs=in.readUnsignedShort(),index=0;
                if(sy< -4||sy>19||runs<1||runs>4096)throw new IOException("Invalid section");
                for(int r=0;r<runs;r++){
                    int len=in.readUnsignedShort(),id=in.readUnsignedShort();
                    if(len<1||index+len>4096||id>=d.palette.length)throw new IOException("Invalid run");
                    consumer.accept(sy,index,len,d.palette[id]);index+=len;
                }
                if(index!=4096)throw new IOException("Incomplete section");
            }
        }catch(IOException ex){throw new IllegalStateException("Invalid "+key+" terrain chunk "+e.getName(),ex);}
    }
    BlockState[] column(int x,int z,int minY,int height){
        var result=new BlockState[height];Arrays.fill(result,Blocks.AIR.defaultBlockState());
        var d=get();if(d==null||x<0||z<0||x>=width||z>=depth)return result;
        final int cell=(x&15)+16*(z&15);
        readChunk(d,x,z,(sy,start,len,s)->{
            int lo=sy*16;
            for(int y=0;y<16;y++){
                int index=y*256+cell,at=lo+y-minY;
                if(at>=0&&at<height&&index>=start&&index<start+len)result[at]=s;
            }
        });
        return result;
    }
    void generate(ForestChunkGenerator.Painter out){
        var d=get();if(d==null)return;
        if(out.minX<0||out.minZ<0||out.minX>=width||out.minZ>=depth)return;
        readChunk(d,out.minX,out.minZ,(sy,start,len,s)->{
            if(s.isAir())return;
            for(int index=start;index<start+len;index++)
                out.put(out.minX+(index&15),sy*16+(index>>8),out.minZ+((index>>4)&15),s);
        });
        // Only a compact extraction pad; preserve surrounding streets/buildings.
        for(var a:d.exits){
            if(!out.intersects(a.x-2,a.z-2,a.x+2,a.z+2))continue;
            for(int dx=-2;dx<=2;dx++)for(int dz=-2;dz<=2;dz++){
                out.put(a.x+dx,a.y-1,a.z+dz,Math.max(Math.abs(dx),Math.abs(dz))==2?Blocks.GREEN_CONCRETE:Blocks.SMOOTH_STONE);
                for(int dy=0;dy<=2;dy++)out.put(a.x+dx,a.y+dy,a.z+dz,Blocks.AIR);
            }
        }
        // Keep the perimeter impassable without changing the visible buildings.
        for(int x=out.minX;x<out.minX+16;x++)for(int z=out.minZ;z<out.minZ+16;z++)
            if(x==0||z==0||x==width-1||z==depth-1)
                for(int y=-64;y<320;y++)out.put(x,y,z,Blocks.BARRIER);
    }
}
