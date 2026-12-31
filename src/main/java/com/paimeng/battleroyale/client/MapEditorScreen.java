package com.paimeng.battleroyale.client;

import com.paimeng.battleroyale.game.mode.BattleModeRegistry;
import com.paimeng.battleroyale.map.*;
import com.paimeng.battleroyale.network.MapEditorSync;
import com.paimeng.battleroyale.network.MapListSync;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.*;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import java.util.*;
import java.util.function.Supplier;

/** 各页只创建本页控件。输入草稿独立于控件寿命，切页、缩放与列表回推不清空编辑。 */
public final class MapEditorScreen extends Screen {
    private enum Page {
        INFO("基本信息"), AREA("选区存档"), TEAM("队伍人机"), ZONE("毒圈配置"),
        LOOT("普通物资"), DROP("空投物资"), MODE("玩法选择"), POINT("物资点位");
        final String title;
        Page(String title) { this.title=title; }
    }
    private static final int WHITE=0xffedf5ff, MUTED=0xffa7bdd1, MINT=0xff63e5cb,
            GOLD=0xffffcd84, RED=0xffff938c, PANEL=0xef101e2d, ROW=0xff1b3044;
    private static final int TOP=38, POOL_LIMIT=16384;
    private final List<GameMap> maps=new ArrayList<>();
    private final List<ArchiveEntry> archives=new ArrayList<>();
    private GameMap draft, detail;
    private List<MapEditorSync.ModeOption> modes = List.of();

    public void setModes(List<MapEditorSync.ModeOption> modes) {
        this.modes = List.copyOf(modes);
        if (detail != null && page == Page.MODE) refresh();
    }
    private final Map<String,String> draftText=new HashMap<>(), edits=new HashMap<>();
    private final Map<Page,Integer> offsets=new EnumMap<>(Page.class);
    private boolean management, requested, picker, dirty, zoneDirty, dragging;
    private Page page=Page.INFO;
    private String notice="", deleting;
    private int left, x, w, y, bottom, scroll, maxScroll, listScroll, maxList, listEnd, listStep;
    private record Label(int x,int y,int width,int color,Supplier<String> text) {}
    private record Placed(AbstractWidget widget,int y) {}
    private final List<Placed> body=new ArrayList<>(), list=new ArrayList<>();
    private final List<Label> labels=new ArrayList<>();
    private final List<int[]> bands=new ArrayList<>();

    public MapEditorScreen(GameMap map) {
        super(Component.literal("地图编辑器"));
        draft=map==null ? new GameMap() : map.copy();
    }
    private GameMap current() { return detail==null ? draft : detail; }
    private boolean showsBattleRoyaleSettings() {
        String modeId=current().effectiveModeId();
        return BattleModeRegistry.CLASSIC.equals(modeId) || BattleModeRegistry.FROZEN.equals(modeId);
    }
    private boolean showsPage(Page candidate) {
        return switch(candidate) {
            case INFO, AREA, MODE, TEAM -> true;
            case ZONE, LOOT, DROP, POINT -> showsBattleRoyaleSettings();
        };
    }
    private Map<String,String> values() { return detail==null ? draftText : edits; }
    private void refresh() { if(minecraft!=null && minecraft.screen==this) init(); }
    public void setArchives(List<ArchiveEntry> entries) {
        archives.clear(); if(entries!=null) archives.addAll(entries);
        if(detail==null || page==Page.AREA) refresh();
    }
    public void setSavedMaps(List<GameMap> entries) {
        maps.clear();
        if(entries!=null) for(var m:entries) if(m!=null) maps.add(m.copy());
        if(detail!=null) {
            GameMap incoming=maps.stream().filter(m->Objects.equals(m.mapId,detail.mapId)).findFirst().orElse(null);
            if(incoming==null) { leave(); return; }
            if(!dirty) {
                if(zoneDirty) incoming.zonePhases=detail.zonePhases;
                detail=incoming.copy();
            } else {
                detail.sourceArchivePath=incoming.sourceArchivePath;
                if(!zoneDirty) {
                    detail.zonePhases=incoming.copy().zonePhases;
                    detail.zoneTtkSeconds=incoming.zoneTtkSeconds;
                }
            }
        }
        refresh();
    }
    public void setMap(GameMap updated) {
        if(updated==null || detail!=null) return;
        if(!Objects.equals(draft.mapId,updated.mapId)) draftText.clear();
        draft=updated.copy(); refresh();
    }
    public void setSelection(boolean present,int minX,int minZ,int maxX,int maxZ) {
        if(detail!=null) return;
        if(present) {
            draft.minX=minX; draft.minZ=minZ; draft.maxX=maxX; draft.maxZ=maxZ;
        }
        notice=present ? "已填入选区" : "当前没有完整选区";
        refresh();
    }
    private void open(GameMap map) {
        detail=map.copy(); page=Page.INFO; edits.clear(); offsets.clear();
        dirty=zoneDirty=picker=false; scroll=0; notice=""; init();
    }
    private void leave() {
        detail=null; edits.clear(); offsets.clear(); dirty=zoneDirty=picker=false;
        management=true; scroll=0; notice=""; MapEditorSync.requestCurrentState(); init();
    }
    private void switchPage(Page next) {
        offsets.put(page,scroll); page=next; scroll=offsets.getOrDefault(page,0); notice=""; init();
    }
    private void tab(boolean manage) {
        management=manage; listScroll=scroll=0; notice=""; init();
    }
    private static String archive(GameMap m) {
        String s=Objects.toString(m.sourceArchivePath,"").trim().replace('\\','/').replaceAll("/+$","");
        return s.substring(s.lastIndexOf('/')+1);
    }
    private void enterGame(GameMap map) {
        if(map.mapId==null || !map.mapId.matches("[A-Za-z0-9_-]+")) { notice="地图 ID 不合法"; return; }
        minecraft.getConnection().sendUnsignedCommand("paimengmods manager game enter "+map.mapId);
        minecraft.setScreen(null);
    }
    private void enterArchive(String name) {
        if(name.isBlank()) { notice="请先关联存档"; return; }
        if(detail!=null && name.matches("[A-Za-z0-9_]+")) minecraft.getConnection().sendUnsignedCommand("paimengmods manager enter "+name);
        else MapEditorSync.enterArchive(name);
        minecraft.setScreen(null);
    }

    // 使用游戏自己的字体、控件坐标和焦点系统；不缩放绘制矩阵，不直接操作全局裁剪状态。
    private class Action extends Button {
        final int tint;
        Action(String text,int px,int py,int width,int height,int tint,Runnable action) {
            super(px,py,width,height,Component.literal(text),b->action.run(),DEFAULT_NARRATION);
            this.tint=tint;
            if(font.width(text)>width-8) setTooltip(Tooltip.create(Component.literal(text)));
        }
        @Override public void renderWidget(GuiGraphics g,int mx,int my,float delta) {
            int a=getX(),b=getY(),r=a+getWidth(),d=b+getHeight();
            boolean hot=active && isHoveredOrFocused();
            g.fill(a,b,r,d,!active ? 0xff1b2733 : hot ? 0xff36556c : tint==MINT ? 0xff15473f : tint==RED ? 0xff462633 : ROW);
            if(hot || tint==MINT) g.fill(a,b,a+2,d,hot ? WHITE : MINT);
            String s=fit(getMessage().getString(),getWidth()-8);
            g.drawString(font,s,a+(getWidth()-font.width(s))/2,b+(getHeight()-font.lineHeight)/2,active?tint:MUTED,false);
        }
    }
    private Action action(String text,int a,int b,int size,int color,Runnable run) {
        return addRenderableWidget(new Action(text,a,b,size,20,color,run));
    }
    private String fit(String s,int width) {
        if(font.width(s)<=width) return s;
        return font.plainSubstrByWidth(s,Math.max(0,width-font.width("…")))+"…";
    }
    @Override protected void init() {
        setFocused(null); clearWidgets(); body.clear(); list.clear(); labels.clear(); bands.clear(); dragging=false;
        bottom=height-23; left=detail==null ? Mth.clamp(width/3,106,240) : Mth.clamp(width/5,88,158);
        x=left+13; w=width-x-16; y=TOP+7;
        if(deleting!=null) {
            action("确认删除",width/2-104,height/2+5,100,RED,()->{
                MapListSync.requestDelete(deleting); deleting=null; notice="已提交删除请求"; init();
            });
            action("取消",width/2+4,height/2+5,100,WHITE,()->{deleting=null; init();});
            return;
        }
        if(detail==null) {
            action("地图添加",7,8,68,management?WHITE:MINT,()->tab(false));
            action("地图管理",79,8,68,management?MINT:WHITE,()->tab(true));
            buildList();
            if(!management) {
                action("保存地图",width-134,8,72,MINT,this::save);
                action("取消",width-57,8,50,WHITE,()->minecraft.setScreen(null));
                basic(); area();
                if(showsPage(Page.POINT)) points();
            }
        } else {
            if(!showsPage(page)) {
                offsets.put(page,scroll);
                page=Page.MODE;
                scroll=0;
            }
            action("返回列表",7,8,left-12,WHITE,this::leave);
            boolean zone=page==Page.ZONE;
            action(zone?"保存毒圈":"保存配置",width-87,8,79,MINT,zone?this::saveZones:this::save);
            var visiblePages=Arrays.stream(Page.values()).filter(this::showsPage).toList();
            int step=Math.min(30,(bottom-TOP)/visiblePages.size());
            for(int i=0;i<visiblePages.size();i++) {
                Page p=visiblePages.get(i);
                addRenderableWidget(new Action(p.title,7,TOP+i*step,left-12,step-2,p==page?MINT:WHITE,()->switchPage(p)));
            }
            switch(page) {
                case INFO -> basic();
                case AREA -> area();
                case TEAM -> teams();
                case ZONE -> zones();
                case LOOT, DROP -> pools(page==Page.DROP);
                case MODE -> modes();
                case POINT -> points();
            }
        }
        maxScroll=Math.max(0,y+5-bottom); position();
        if(!requested) {
            requested=true; MapEditorSync.requestArchives(); MapListSync.requestList(); MapEditorSync.requestCurrentState();
        }
    }
    private void buildList() {
        listEnd=management?width-10:left-4; listStep=management?46:59;
        int n=management?maps.size():archives.size();
        maxList=Math.max(0,n*listStep-(bottom-TOP));
        for(int i=0;i<n;i++) {
            int b=TOP+i*listStep;
            if(management) {
                GameMap m=maps.get(i);
                String title=m.displayName==null || m.displayName.isBlank()?m.mapId:m.displayName;
                list.add(new Placed(action(title,9,b+2,listEnd-151,WHITE,()->open(m)),b+2));
                list.add(new Placed(action("进入游戏维度",listEnd-137,b+2,86,MINT,()->enterGame(m)),b+2));
                list.add(new Placed(action("删除",listEnd-46,b+2,44,RED,()->{deleting=m.mapId; init();}),b+2));
            } else {
                var a=archives.get(i);
                list.add(new Placed(action("进入副本",10,b+30,listEnd-17,WHITE,()->enterArchive(a.name())),b+30));
            }
        }
    }
    private void position() {
        scroll=Mth.clamp(scroll,0,maxScroll); listScroll=Mth.clamp(listScroll,0,maxList);
        clip(body,scroll); clip(list,listScroll);
    }
    private void clip(List<Placed> items,int offset) {
        for(var item:items) {
            var widget=item.widget(); int b=item.y()-offset; widget.setY(b);
            widget.visible=b>=TOP && b+widget.getHeight()<=bottom;
            if(!widget.visible && getFocused()==widget) setFocused(null);
        }
    }
    private void heading(String s) {
        bands.add(new int[]{y,y+20});
        labels.add(new Label(x+7,y+5,w-12,MINT,()->s)); y+=27;
    }
    private void line(String s) { live(()->s,MUTED); }
    private void live(Supplier<String> text,int color) {
        labels.add(new Label(x,y,w,color,text)); y+=Math.max(16,font.lineHeight+5);
    }
    private void row(String a,Runnable first,String b,Runnable second) {
        int half=(w-6)/2;
        body.add(new Placed(action(a,x,y,half,WHITE,first),y));
        body.add(new Placed(action(b,x+half+6,y,w-half-6,b.equals("删除")?RED:WHITE,second),y)); y+=27;
    }
    private Action full(String title,Runnable run) {
        Action a=action(title,x,y,w,WHITE,run); body.add(new Placed(a,y)); y+=26; return a;
    }
    private static String text(Object v) {
        if(v instanceof Double d && d==Math.rint(d)) return Long.toString(d.longValue());
        return Objects.toString(v,"");
    }
    private String value(String key,Object original) { return values().getOrDefault(key,text(original)); }
    private int integer(String key,int original,int min,int max) {
        long n=original;
        try { n=Long.parseLong(value(key,original)); } catch(NumberFormatException ignored) {}
        return (int)Math.max(min,Math.min(max,n));
    }
    private double decimal(String key,double original,double min,double max) {
        double n=original;
        try { n=Double.parseDouble(value(key,original)); } catch(NumberFormatException ignored) {}
        return Mth.clamp(Double.isFinite(n)?n:min,min,max);
    }
    private EditBox field(String key,String title,Object original,int limit) {
        return field(key,title,original,limit,false);
    }
    private EditBox poolField(String key,String title,String original,int limit) {
        return field(key,title,original,limit,true);
    }
    private EditBox field(String key,String title,Object original,int limit,boolean clearable) {
        int clearWidth=48, reserved=clearable?clearWidth+6:0;
        boolean number=original instanceof Number;
        int size=number?Math.min(92,Math.max(56,w/4)):w-reserved;
        boolean inline=number && font.width(title)+size+10<=w;
        labels.add(new Label(x,y+(inline?5:0),inline?w-size-6:w,WHITE,()->title));
        if(!inline) y+=Math.max(14,font.lineHeight+4);
        EditBox f=new EditBox(font,x+w-size-reserved,y,size,20,Component.literal(title));
        f.setMaxLength(limit);
        f.setValue(value(key,original));
        f.moveCursorToEnd(); f.setHighlightPos(f.getValue().length());
        if(number) f.setFilter(s->original instanceof Double ? s.matches("[0-9]*\\.?[0-9]*") : s.matches("[0-9]*"));
        f.setTextColor(WHITE);
        f.setResponder(s->{
            notice="";
            values().put(key,s);
            if(detail!=null) { if(key.startsWith("zone:")) zoneDirty=true; else dirty=true; }
        });
        body.add(new Placed(addRenderableWidget(f),y));
        if(clearable) {
            Button clear=Button.builder(Component.literal("清空"),button->f.setValue(""))
                    .bounds(x+w-clearWidth,y,clearWidth,20).build();
            body.add(new Placed(addRenderableWidget(clear),y));
        }
        y+=29; return f;
    }
    private void num(String key,String title,Number n) { field(key,title,n,n instanceof Double?24:10); }
    private void basic() {
        GameMap m=current(); heading(detail==null?"新建地图  /  编辑副本":"地图标识");
        field("id",detail==null?"地图 ID · 字母数字下划线":"地图 ID · 只读",m.mapId,64).setEditable(detail==null);
        field("name","显示名称",m.displayName,128);
        if(detail==null || !showsBattleRoyaleSettings()) return;
        heading("航线与轰炸区");
        num("speed","飞行速度  0.5~20 格/刻",m.flightSpeed);
        live(()->"每秒飞行 "+text(decimal("speed",m.flightSpeed,.5,20)*20)+" 格",MUTED);
        num("red","轰炸半径  20~150 格",m.redZoneRadius);
        num("interval","轰炸间隔  30~600 秒",m.redZoneIntervalSeconds);
        live(()->"每 "+integer("interval",m.redZoneIntervalSeconds,30,600)+" 秒一次 · 半径 "+integer("red",m.redZoneRadius,20,150)+" 格",GOLD);
    }
    private void area() {
        GameMap m=current(); heading("选区范围");
        line("X    "+m.minX+"  ~  "+m.maxX); line("Z    "+m.minZ+"  ~  "+m.maxZ);
        if(detail==null) {
            row("使用当前选区",MapEditorSync::requestSelection,"清空选区",()->{
                MapEditorSync.clearSelection(); m.minX=m.minZ=m.maxX=m.maxZ=0; notice="已清空选区"; init();
            }); return;
        }
        heading("源存档"); String source=archive(m);
        live(()->source.isEmpty()?"未关联 · 请先选择存档":source,source.isEmpty()?GOLD:MINT);
        if(!source.isEmpty()) line(m.sourceArchivePath);
        full(picker?"收起存档列表":source.isEmpty()?"关联存档":"更换关联存档",()->{
            picker=!picker; if(picker) MapEditorSync.requestArchives(); init();
        });
        if(picker) {
            line("点击存档立即保存关联");
            row("刷新存档",MapEditorSync::requestArchives,"收起",()->{picker=false;init();});
            if(archives.isEmpty()) line("import 目录中暂无存档");
            for(var a:archives) full(a.name(),()->{
                MapEditorSync.linkArchive(m.mapId,a.name()); picker=false; notice="已提交关联："+a.name(); init();
            });
        }
        full("进入编辑副本去圈选",()->enterArchive(source)).active=!source.isEmpty();
        full(showsBattleRoyaleSettings()?"进入游戏维度配物资":"进入游戏维度",()->enterGame(m));
    }
    private int teamCount() { return integer("teams",detail.maxTeams,2,25); }
    private int teamSize() { return integer("size",detail.maxTeamSize,1,4); }
    private int capacity() { return teamCount()*teamSize(); }
    private int tdmSize() { return integer("tdmSize", detail.getTdmTeamSize(), 1, GameMap.MAX_TDM_TEAM_SIZE); }
    private void teams() {
        boolean tdm = BattleModeRegistry.TDM.equals(detail.effectiveModeId());
        boolean assault = BattleModeRegistry.ASSAULT.equals(detail.effectiveModeId());
        heading("队伍与开局");
        if (tdm) live(()->"红队最多 "+tdmSize()+" 人 · 蓝队最多 "+tdmSize()+" 人",MINT);
        else if (showsBattleRoyaleSettings()) live(()->teamCount()+" 队 × "+teamSize()+" 人 = "+capacity()+" 人",MINT);
        num("rooms","最大并发房间数  1~8",detail.maxRooms);
        live(()->"同一张地图可同时进行的独立对局数量",MINT);
        live(()->"当前运行中房间："+detail.runningRooms+" / "+integer("rooms",detail.maxRooms,1,8),GOLD);
        if (assault) {
            num("tdmSize", "攻守双方每队最多  1~" + GameMap.MAX_TDM_TEAM_SIZE, detail.getTdmTeamSize());
            num("tdmRequired", "自动开局所需真人数", detail.tdmRequiredPlayers);
            num("tdmBots", "攻防人机填充数", detail.getAssaultBotFill());
            line("普通攻防：红蓝共用额度；纯 NPC 攻方：此额度只补蓝方。");
            num("warm", "准备倒计时  10~1800 秒", detail.warmupSeconds);
            return;
        }
        if (tdm) {
            num("tdmSize", "红队／蓝队每队最多  1~" + GameMap.MAX_TDM_TEAM_SIZE, detail.getTdmTeamSize());
            num("tdmBots", "人机填充总数", detail.getTdmBotFill());
            live(() -> "最多填充 " + (2 * tdmSize() - 1) + " 名，不超过任一阵营人数上限", GOLD);
            num("tdmRequired", "自动开局所需真人数", detail.tdmRequiredPlayers);
            num("warm", "准备倒计时  10~1800 秒", detail.warmupSeconds);
            return;
        }
        if (!showsBattleRoyaleSettings()) {
            line("外部玩法的声明参数在「玩法选择」页查看");
            return;
        }
        num("teams","最大队伍数  2~25",detail.maxTeams);
        num("size","每队人数  1~4",detail.maxTeamSize);
        num("required","开局人数  1~总人数",detail.requiredPlayersToStart);
        num("warm","热身时间  10~1800 秒",detail.warmupSeconds);
        live(()->"满 "+integer("required",detail.requiredPlayersToStart,1,capacity())+" 人开始热身 · "+integer("warm",detail.warmupSeconds,10,1800)+" 秒",GOLD);
        heading("人机补充");
        num("bots","填补上限  0~100",detail.maxBotFill);
        num("wave","基础间隔  10~600 秒",detail.botWaveIntervalSeconds);
        live(()->{int n=integer("wave",detail.botWaveIntervalSeconds,10,600); return "实际间隔  "+n+"~"+text(n*1.5)+" 秒";},MINT);
        line("常规 1~2 名，另尝试骚扰 1 名"); line("骚扰距离 15~50 格 · 共用名额");
    }
    private void modes() {
        String selected = detail.effectiveModeId();
        var options = modes.isEmpty() ? List.of(
                new MapEditorSync.ModeOption(BattleModeRegistry.CLASSIC, "经典模式", true),
                new MapEditorSync.ModeOption(BattleModeRegistry.FROZEN, "极寒模式", true),
                new MapEditorSync.ModeOption(BattleModeRegistry.TDM, "团队竞技", true),
                new MapEditorSync.ModeOption(BattleModeRegistry.ASSAULT, "攻防模式", true)) : modes;
        heading("玩法选择 · 单选");
        if (options.stream().noneMatch(mode -> mode.id().equals(selected))) {
            line("当前玩法未注册：" + selected);
        }
        // 内置选项放在前面，参数紧跟其后；外部选项多时仍可滚动选择。
        for (var mode : options.subList(0, Math.min(4, options.size()))) modeButton(mode, selected);
        switch (selected) {
            case BattleModeRegistry.CLASSIC -> { }
            case BattleModeRegistry.FROZEN -> {
                heading("极寒参数");
                num("storms","暴风雪次数  1~10",detail.blizzardCount);
                num("duration","暴风雪时长  30~600 秒",detail.blizzardDurationSeconds);
                num("clear","晴天时长  30~600 秒",detail.clearWeatherDurationSeconds);
            }
            case BattleModeRegistry.TDM -> {
                heading("团队竞技参数");
                num("tdmKills", "目标团队击杀数  1~" + GameMap.MAX_TDM_KILL_TARGET, detail.tdmKillTarget);
                num("tdmRespawn", "复活延迟秒数  1~" + GameMap.MAX_TDM_RESPAWN_DELAY, detail.tdmRespawnDelay);
                poolField("tdmPool", "武器自选终端池 · 可粘贴长文本", detail.tdmTerminalPool, GameMap.MAX_TDM_POOL_LENGTH);
                line("|| 分组，|and| 绑定；末尾空格加数量");
                line("支持普通物资池的 NBT 写法；留空使用默认池");
                heading("红蓝出生点");
                line("进入游戏维度，用红方或蓝方出生点工具右键标记");
                line("已保存：红队 " + detail.syncedRedSpawns + " 个，蓝队 " + detail.syncedBlueSpawns + " 个");
                line("未标记的阵营将使用地图安全出生区");
                heading("商店点位");
                line("已保存：" + detail.syncedShops + " 个");
                line("在编辑副本用商店工具右键标记，左键或潜行右键删除");
                line("保存地图后，新建团队竞技房间时自动生成终端");
            }
            case BattleModeRegistry.ASSAULT -> {
                heading("攻防规则 · 红方进攻／蓝方防守");
                full("进攻方纯 NPC 模式：" + (detail.assaultAttackersNpcOnly ? "开启" : "关闭"), () -> {
                    detail.assaultAttackersNpcOnly = !detail.assaultAttackersNpcOnly;
                    dirty = true;
                    init();
                });
                line("开启后，真人全部守蓝方，红方由人机补满。");
                boolean respawn = Boolean.parseBoolean(value("defenderRespawn", Boolean.toString(detail.defenderRespawn)));
                full("守方自动复活：" + (respawn ? "开启" : "关闭"), () -> {
                    detail.defenderRespawn = !respawn;
                    dirty = true;
                    init();
                });
                num("assaultDelay", "守方复活延迟（秒）", detail.assaultRespawnDelay);
                // 不在粘贴时截断；保存时按整段文本的 UTF-8 字节数校验。
                poolField("attackLoadout", "攻方固定配装 · 可粘贴长文本", detail.assaultAttackerLoadout, Integer.MAX_VALUE);
                poolField("defendLoadout", "守方固定配装 · 可粘贴长文本", detail.assaultDefenderLoadout, Integer.MAX_VALUE);
                line("|| 分组，|and| 绑定；所有组都发放，支持数量和 NBT。");
                line("留空、写法无效或超过背包容量时使用基础装备。");
                line("已保存出生点：红方 " + detail.syncedRedSpawns + " 个，蓝方 " + detail.syncedBlueSpawns + " 个");
                if (detail.assaultObjective == null) line("未设置据点 · 开局前请先圈选。");
                else {
                    var a = detail.assaultObjective;
                    line("据点角 A：" + a.minX() + ", " + a.minY() + ", " + a.minZ());
                    line("据点角 B：" + a.maxX() + ", " + a.maxY() + ", " + a.maxZ());
                }
                line("在编辑副本持据点工具右键两个角，潜行右键清除，之后保存地图。");
                line("进攻路线：在编辑副本拿起绘制工具，右键地面布点，潜行右键分线。");
                line("对空右键查看，左键撤销最新点，潜行左键清空；修改后请保存地图。");
            }
            default -> modepackParameters(selected);
        }
        if (options.size() > 4) {
            heading("外部玩法");
            for (var mode : options.subList(4, options.size())) modeButton(mode, selected);
        }
    }

    private void modepackParameters(String selected) {
        var mode = modes.stream().filter(option -> option.id().equals(selected)).findFirst().orElse(null);
        if (mode == null || mode.parameters().isEmpty()) {
            line("当前玩法没有可显示的参数声明");
            return;
        }
        heading("模式包参数 · 服务端默认值");
        mode.parameters().forEach(this::line);
        line("允许覆盖的参数可在地图 JSON 中设置");
    }

    private void modeButton(MapEditorSync.ModeOption mode, String selected) {
        boolean checked = mode.id().equals(selected);
        String title = (checked ? "● " : "○ ") + mode.name() + (mode.playable() ? "" : " · 暂不可开局");
        body.add(new Placed(action(title, x, y, w, checked ? MINT : WHITE, () -> {
            if (checked) return;
            detail.modeId = mode.id();
            // 只切换显示依据；旧字段与输入草稿继续交给原有保存逻辑。
            dirty = true;
            scroll = 0;
            init();
        }), y));
        y += 26;
    }
    private void pools(boolean drop) {
        String key=drop?"drop":"pool", original=drop?detail.airdropLootPool:detail.lootPool;
        heading(drop?"空投物资池":"普通物资池");
        EditBox box=poolField(key,"物品列表 · 可粘贴长文本",original,POOL_LIMIT);
        box.setHint(Component.literal("minecraft:apple 2"));
        live(()->box.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8).length+" / "+POOL_LIMIT+" 字节",MINT);
        line("|| 分组，|and| 绑定同刷"); line("末尾空格加数量，例如："); line("minecraft:apple 2 || minecraft:bread");
        if(drop) {
            num("drops","空投上限  0~20",detail.maxAirdrops);
            String stages=detail.airdropStages==null || detail.airdropStages.isEmpty()?"2,4":String.join(",",detail.airdropStages.stream().map(String::valueOf).toList());
            field("stages","触发阶段  1~"+ZonePhaseConfig.MAX_PHASES+" · 例 2,4",stages,128);
        } else num("boxes","物资箱上限  1~10000",detail.maxLootBoxes);
    }
    private double radius() { return Math.min(Math.abs(detail.maxX-detail.minX),Math.abs(detail.maxZ-detail.minZ))/2.0; }
    private void zones() {
        if(detail.zonePhases==null) detail.zonePhases=new ArrayList<>();
        heading("圈外淘汰 · 单独保存");
        num("zone:global","全局淘汰  1~3600 秒",detail.zoneTtkSeconds);
        line("阶段淘汰填 0 跟随全局"); line("清空阶段并保存可恢复默认");
        for(int i=0;i<detail.zonePhases.size();i++) {
            final int index=i; var p=detail.zonePhases.get(i); String k="zone:"+i+":";
            heading("阶段 "+(i+1));
            num(k+"wait","等待  30~900 秒",p.waitTime); num(k+"shrink","缩圈  30~900 秒",p.shrinkTime);
            num(k+"radius","半径  0~"+text(radius())+" 格",p.radius); num(k+"ttk","淘汰  0~3600 秒",p.zoneTtkSeconds);
            full("删除阶段 "+(i+1),()->{readZones(); detail.zonePhases.remove(index); zoneDirty=true; init();});
        }
        full("添加阶段  "+detail.zonePhases.size()+" / "+ZonePhaseConfig.MAX_PHASES,()->{
            readZones(); int n=detail.zonePhases.size(); if(n>=ZonePhaseConfig.MAX_PHASES) return;
            double r=n==0?radius():detail.zonePhases.get(n-1).radius;
            detail.zonePhases.add(new ZonePhaseConfig(ZonePhaseConfig.MAX_SECONDS,60,r*.6,com.paimeng.battleroyale.zone.ZoneStages.defaultTtkAt(n)));
            zoneDirty=true; scroll=Math.max(0,y-32-TOP); init();
        }).active=detail.zonePhases.size()<ZonePhaseConfig.MAX_PHASES;
        row("保存毒圈",this::saveZones,"收起",()->switchPage(Page.INFO));
    }
    private void readZones() {
        for(int i=0;i<detail.zonePhases.size();i++) {
            var p=detail.zonePhases.get(i); String k="zone:"+i+":";
            p.waitTime=integer(k+"wait",p.waitTime,30,900); p.shrinkTime=integer(k+"shrink",p.shrinkTime,30,900);
            p.radius=decimal(k+"radius",p.radius,0,radius()); p.zoneTtkSeconds=decimal(k+"ttk",p.zoneTtkSeconds,0,3600);
            p.clampIntoRange(radius());
        }
        edits.keySet().removeIf(k->k.startsWith("zone:") && !k.equals("zone:global"));
    }
    private void saveZones() {
        readZones(); detail.zoneTtkSeconds=decimal("zone:global",detail.zoneTtkSeconds,1,3600);
        edits.remove("zone:global"); zoneDirty=false;
        MapEditorSync.saveZonePhases(detail.mapId,detail.zonePhases,detail.zoneTtkSeconds);
        notice="已发送毒圈配置 · "+detail.zonePhases.size()+" 阶段"; init();
    }
    private static String pointKey(LootPoint p) { return "point:"+p.x()+":"+p.y()+":"+p.z()+":"; }
    private void points() {
        GameMap m=current();
        if(detail!=null) {
            heading("手动物资点"); line("进入游戏维度放置或调整"); full("进入游戏维度配物资",()->enterGame(m));
        }
        if(m.lootPoints==null) m.lootPoints=new ArrayList<>();
        heading("地标物资点  /  "+m.lootPoints.size());
        if(detail==null) line("副本中用 loot_tool 左键添加");
        for(int i=0;i<m.lootPoints.size();i++) {
            final int index=i; LootPoint p=m.lootPoints.get(i); String k=pointKey(p);
            line("#"+(i+1)+"   "+text(p.x())+", "+p.y()+", "+text(p.z()));
            field(k+"name","地标名称",p.name(),128); num(k+"font","字号  6~32",p.fontSize());
            row("更新",()->{
                applyPoint(index); if(detail==null) MapEditorSync.renameLoot(index,p.name(),p.fontSize());
                notice=detail==null?"已发送物资点更新":"已更新，记得保存配置"; init();
            },"删除",()->{
                values().keySet().removeIf(s->s.startsWith(k));
                if(detail==null) MapEditorSync.deleteLoot(index);
                else { m.lootPoints.remove(index); dirty=true; notice="已删除，记得保存配置"; init(); }
            });
        }
    }
    private void applyPoint(int i) {
        LootPoint p=current().lootPoints.get(i); String k=pointKey(p);
        String name=value(k+"name",p.name()).trim(); int size=integer(k+"font",p.fontSize(),6,32);
        if(detail==null) {
            p.setName(name); p.setFontSize(size);
        } else {
            // GameMap.copy 只复制列表，不能修改原列表中共享的地标。
            detail.lootPoints.set(i,new LootPoint(p.x(),p.y(),p.z(),name.isEmpty()?p.name():name,size));
            dirty=true;
        }
        values().remove(k+"name"); values().remove(k+"font");
    }
    private void save() {
        GameMap m=current(); String id=value("id",m.mapId).trim();
        if(!id.matches("[A-Za-z0-9_]+")) { notice="地图 ID 只能用字母数字下划线"; return; }
        if(detail==null) {
            if(!id.equals(draft.mapId) && maps.stream().anyMatch(g->id.equals(g.mapId))) { notice="地图 ID 已存在，请换一个"; return; }
            if(m.minX==0 && m.maxX==0 && m.minZ==0 && m.maxZ==0) { notice="请先使用当前选区"; return; }
            m.mapId=id; m.displayName=value("name",m.displayName).trim(); m.normalizeFlightSpeed(); m.normalizeMatchLimits();
            MapEditorSync.sendSave(m,false); draftText.clear(); tab(true); notice="已发送地图保存请求"; return;
        }
        if(!id.equals(detail.mapId)) { notice="不能修改已有地图 ID"; return; }
        if(value("pool",m.lootPool).trim().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>POOL_LIMIT
                || value("drop",m.airdropLootPool).trim().getBytes(java.nio.charset.StandardCharsets.UTF_8).length>POOL_LIMIT) {
            notice="物资池超过 16384 字节，请缩短后保存"; return;
        }
        String tdmPool = value("tdmPool",m.tdmTerminalPool).trim();
        if (tdmPool.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > GameMap.MAX_TDM_POOL_LENGTH) {
            notice="武器自选池超过 4096 字节，请缩短后保存"; return;
        }
        m.displayName=value("name",m.displayName).trim(); m.flightSpeed=decimal("speed",m.flightSpeed,.5,20);
        m.maxRooms=integer("rooms",m.maxRooms,1,8);
        m.maxTeams=teamCount(); m.maxTeamSize=teamSize(); m.requiredPlayersToStart=integer("required",m.requiredPlayersToStart,1,capacity());
        m.warmupSeconds=integer("warm",m.warmupSeconds,10,1800); m.maxBotFill=integer("bots",m.maxBotFill,0,100);
        m.botWaveIntervalSeconds=integer("wave",m.botWaveIntervalSeconds,10,600);
        m.redZoneRadius=integer("red",m.redZoneRadius,20,150); m.redZoneIntervalSeconds=integer("interval",m.redZoneIntervalSeconds,30,600);
        m.blizzardCount=integer("storms",m.blizzardCount,1,10); m.blizzardDurationSeconds=integer("duration",m.blizzardDurationSeconds,30,600);
        m.clearWeatherDurationSeconds=integer("clear",m.clearWeatherDurationSeconds,30,600);
        m.tdmTeamSize = tdmSize();
        m.tdmBotFill = integer("tdmBots", m.tdmBotFill, 0, 2 * m.tdmTeamSize - 1);
        m.tdmRequiredPlayers = integer("tdmRequired", m.tdmRequiredPlayers, 1, 2 * m.tdmTeamSize);
        m.tdmKillTarget=integer("tdmKills",m.tdmKillTarget,1,GameMap.MAX_TDM_KILL_TARGET);
        m.tdmRespawnDelay=integer("tdmRespawn",m.tdmRespawnDelay,1,GameMap.MAX_TDM_RESPAWN_DELAY);
        m.tdmTerminalPool=tdmPool;
        String attack = value("attackLoadout", m.assaultAttackerLoadout).trim();
        String defend = value("defendLoadout", m.assaultDefenderLoadout).trim();
        if (GameMap.isAssaultLoadoutTooLong(attack) || GameMap.isAssaultLoadoutTooLong(defend)) {
            String role = GameMap.isAssaultLoadoutTooLong(attack) ? "攻方" : "守方";
            notice=role + "配装超过 " + GameMap.MAX_ASSAULT_LOADOUT + " 字节，请缩短后保存";
            return;
        }
        m.assaultAttackerLoadout=attack;
        m.assaultDefenderLoadout=defend;
        m.assaultRespawnDelay=integer("assaultDelay",m.assaultRespawnDelay,1,GameMap.MAX_TDM_RESPAWN_DELAY);
        m.copyMode(m);
        m.normalizeMatchLimits();
        m.lootPool=value("pool",m.lootPool).trim(); m.airdropLootPool=value("drop",m.airdropLootPool).trim();
        m.maxLootBoxes=integer("boxes",m.maxLootBoxes,1,10000); m.maxAirdrops=integer("drops",m.maxAirdrops,0,20);
        Set<Integer> stages=new TreeSet<>();
        for(String token:value("stages","").split("[,，;；/\\s]+")) try {
            int n=Integer.parseInt(token); if(n>=1 && n<=ZonePhaseConfig.MAX_PHASES) stages.add(n);
        } catch(NumberFormatException ignored) {}
        if(!stages.isEmpty()) m.airdropStages=new ArrayList<>(stages);
        m.normalizeLootConfiguration();
        if(m.lootPoints!=null) for(int i=0;i<m.lootPoints.size();i++) applyPoint(i);
        MapEditorSync.sendSave(m,true); dirty=false; edits.keySet().removeIf(k->!k.startsWith("zone:"));
        notice=zoneDirty?"配置已发送 · 毒圈还需单独保存":"已发送地图配置"; init();
    }

    private static void guard(EditBox f) {
        int n=f.getValue().length();
        if(f.getCursorPosition()>=0 && f.getCursorPosition()<=n) {
            try { f.getHighlighted(); return; } catch(IndexOutOfBoundsException ignored) {}
        }
        f.setCursorPosition(n); f.setHighlightPos(n);
    }
    private void drawList(GuiGraphics g,int mx,int my) {
        int size=management?maps.size():archives.size();
        g.enableScissor(4,TOP,listEnd,bottom);
        try {
            if(size==0) g.drawString(font,management?"暂无地图 · 在地图添加页新建":"暂无可导入存档",10,TOP+8,MUTED,false);
            for(int i=0;i<size;i++) {
                int b=TOP+i*listStep-listScroll; if(b+listStep<TOP || b>=bottom) continue;
                g.fill(7,b,listEnd,b+listStep-4,mx>=7 && mx<listEnd && my>=b && my<b+listStep-4?0xff23394c:PANEL);
                if(management) {
                    GameMap m=maps.get(i); String a=archive(m);
                    String s="ID  "+m.mapId+"   /   "+(a.isBlank()?"未关联":a)+"   /   地标 "+(m.lootPoints==null?0:m.lootPoints.size());
                    g.drawString(font,fit(s,listEnd-20),12,b+27,MUTED,false);
                } else {
                    var a=archives.get(i);
                    g.drawString(font,fit(a.name(),listEnd-14),10,b+3,WHITE,false);
                    g.drawString(font,fit(a.displayStatus(),listEnd-14),10,b+16,MUTED,false);
                }
            }
        } finally { g.disableScissor(); }
        bar(g,listEnd+1,listScroll,maxList);
    }
    private int thumb(int max) { int track=bottom-TOP; return Math.max(12,track*track/(track+max)); }
    private void bar(GuiGraphics g,int a,int offset,int max) {
        if(max<=0) return;
        int h=thumb(max), b=TOP+(int)((bottom-TOP-h)*(double)offset/max);
        g.fill(a,TOP,a+3,bottom,ROW); g.fill(a,b,a+3,b+h,MINT);
    }
    @Override public void render(GuiGraphics g,int mx,int my,float delta) {
        renderBackground(g); g.fill(0,0,width,height,0xe408111c);
        if(deleting!=null) {
            g.fill(width/2-114,height/2-35,width/2+114,height/2+35,PANEL);
            g.drawCenteredString(font,fit("确认删除地图 "+deleting+"？",215),width/2,height/2-20,RED);
            super.render(g,mx,my,delta); return;
        }
        g.fill(0,0,width,34,PANEL); g.fill(0,33,width,34,ROW);
        if(detail==null) drawList(g,mx,my);
        else {
            g.fill(4,TOP,left,bottom,PANEL);
            g.drawString(font,fit(page.title+"  /  "+detail.mapId,width-x-94),x,14,WHITE,false);
        }
        if(detail!=null || !management) {
            g.fill(x-7,TOP,width-5,bottom,PANEL);
            g.enableScissor(x-6,TOP,width-10,bottom);
            try {
                for(int[] band:bands) g.fill(x,band[0]-scroll,x+w,band[1]-scroll,ROW);
                for(Label label:labels) {
                    int b=label.y()-scroll; if(b<TOP || b+font.lineHeight>bottom) continue;
                    String s=label.text().get();
                    g.drawString(font,fit(s,label.width()),label.x(),b,label.color(),false);
                    if(mx>=label.x() && mx<label.x()+label.width() && my>=b && my<b+font.lineHeight && font.width(s)>label.width())
                        setTooltipForNextRenderPass(Component.literal(s));
                }
            } finally { g.disableScissor(); }
            bar(g,width-10,scroll,maxScroll);
        }
        for(var p:body) if(p.widget() instanceof EditBox f && f.visible) {
            guard(f);
            if(f.isFocused()) g.fill(f.getX(),f.getY()+20,f.getX()+f.getWidth(),f.getY()+21,MINT);
        }
        String status=detail==null?(management?"点击地图名称编辑 · 进入按钮才会传送":"选择存档进入副本，圈选后保存"):
                (dirty?"配置未保存  ":"")+(zoneDirty?"毒圈未保存":"");
        if(status.isBlank()) status=showsPage(Page.ZONE)?"滚轮浏览 · 毒圈单独保存":"滚轮浏览";
        String msg=notice.isBlank()?status:notice;
        g.drawString(font,fit(msg,width-20),10,height-16,notice.isBlank() && !dirty && !zoneDirty?MUTED:GOLD,false);
        super.render(g,mx,my,delta);
    }
    @Override public boolean mouseScrolled(double mx,double my,double amount) {
        if(deleting!=null) return true;
        if(detail==null && (management || mx<left)) listScroll-=(int)Math.round(amount*25);
        else scroll-=(int)Math.round(amount*24);
        position(); return true;
    }
    private void dragTo(double my) {
        int h=thumb(maxScroll); scroll=(int)Math.round((my-TOP-h*.5)*maxScroll/Math.max(1,bottom-TOP-h)); position();
    }
    @Override public boolean mouseClicked(double mx,double my,int button) {
        if(deleting==null && button==0 && my>=TOP && my<bottom) {
            if(maxScroll>0 && mx>=width-14) { dragging=true; dragTo(my); return true; }
            if(detail==null && management && mx>=7 && mx<listEnd-141) {
                int local=(int)my-TOP+listScroll,index=local/listStep;
                if(index<maps.size() && local%listStep<listStep-4) { open(maps.get(index)); return true; }
            }
        }
        boolean handled=super.mouseClicked(mx,my,button);
        // 按钮回调可能已经重建页面，不能让已移除的按钮继续接收键盘事件。
        if(getFocused()!=null && !children().contains(getFocused())) setFocused(null);
        return handled;
    }
    @Override public boolean mouseDragged(double mx,double my,int button,double dx,double dy) {
        if(dragging) { dragTo(my); return true; }
        return super.mouseDragged(mx,my,button,dx,dy);
    }
    @Override public boolean mouseReleased(double mx,double my,int button) {
        dragging=false; return super.mouseReleased(mx,my,button);
    }
    @Override public boolean keyPressed(int key,int scan,int mods) {
        if(key==256 && deleting!=null) { deleting=null; init(); return true; }
        return super.keyPressed(key,scan,mods);
    }
}
