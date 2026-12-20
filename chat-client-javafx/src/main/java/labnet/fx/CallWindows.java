package labnet.fx;

import com.fasterxml.jackson.databind.JsonNode;
import javafx.application.Platform;
import javafx.animation.Timeline;
import javafx.animation.KeyFrame;
import javafx.util.Duration;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.image.Image;
import javafx.scene.image.ImageView;
import javafx.scene.layout.*;
import javafx.stage.Stage;
import javafx.stage.Window;
import labnet.fx.model.AccountContext;
import labnet.media.live.MediaClient;
import labnet.media.live.MediaDevices;
import labnet.media.live.DeviceWorker;
import labnet.protocol.JsonCodec;
import java.io.ByteArrayInputStream;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** Independent nonmodal calls for each signed-in account. Never opens a device on the FX thread. */
public final class CallWindows implements AutoCloseable {
    private final String host;private final Supplier<Window> owner;
    private final Map<AccountContext,Live> live=new HashMap<>();
    private final Map<AccountContext,Invite> invites=new HashMap<>();
    private final Map<AccountContext,JsonNode> latest=new HashMap<>();
    private final Map<AccountContext,String> starting=new HashMap<>();
    private boolean closed;
    private final Map<AccountContext,Preferences> preferences=new WeakHashMap<>();
    private static final class Preferences {String mic="",speaker="",camera="";int quality,rotation;boolean mirror;}
    private record Invite(String id,Alert dialog){}
    /** Sets the media host and window owner shared by call dialogs. */
    public CallWindows(String host,Supplier<Window> owner){this.host=host;this.owner=owner;}
    /** Starts the requested media mode in the account's current chat if no call is already pending. */
    public void start(AccountContext account,String media){
        if(closed||!account.callsSupported()||live.containsKey(account)||starting.containsKey(account))return;
        long chat=account.chatId(account.current());if(chat<=0)return;
        request(account,JsonCodec.object("CALL_START").put("chatId",chat).put("media",media).put("operationId",UUID.randomUUID().toString()),"");
    }
    /** Sends the account's call request and tracks the expected call while waiting for a grant. */
    private void request(AccountContext account,com.fasterxml.jackson.databind.node.ObjectNode request,String expected){
        starting.put(account,expected);
        account.operation(request).whenComplete((reply,error)->{
            String pending=starting.remove(account);
            if(error!=null){if(pending!=null&&!closed)account.notice("Call failed: "+UiText.describe(error));return;}
            String id=reply.path("callId").asText();
            if(closed||pending==null||!account.online()){if(account.online())account.operation(JsonCodec.object("CALL_LEAVE").put("callId",id));return;}
            if(!"CALL_JOINED".equals(reply.path("type").asText())){account.notice("Invalid call reply");return;}
            var call=new Live(account,reply);live.put(account,call);var state=latest.get(account);if(state!=null&&id.equals(state.path("callId").asText()))call.state(state);
        });
    }
    /** Routes a signaling event to the account's invitation, pending request or live window. */
    public void event(AccountContext account,JsonNode event){
        if(closed)return;String type=event.path("type").asText(),id=event.path("callId").asText();
        switch(type){
            case "CALL_DISCONNECTED" -> stop(account,false);
            case "CALL_INVITE" -> {
                if(live.containsKey(account)||starting.containsKey(account)||invites.containsKey(account)){account.operation(JsonCodec.object("CALL_LEAVE").put("callId",id));return;}
                var accept=new ButtonType("Accept",ButtonBar.ButtonData.OK_DONE);var decline=new ButtonType("Decline",ButtonBar.ButtonData.CANCEL_CLOSE);
                var dialog=new Alert(Alert.AlertType.CONFIRMATION,event.path("initiator").asText()+" invites "+account.name()+" to a "+event.path("media").asText().toLowerCase(Locale.ROOT)+" call",accept,decline);
                if(owner.get()!=null)dialog.initOwner(owner.get());dialog.getDialogPane().getStylesheets().add(Objects.requireNonNull(CallWindows.class.getResource("style.css")).toExternalForm());dialog.getDialogPane().getStyleClass().add("call-dialog");dialog.setTitle("Incoming call — "+account.name());dialog.setHeaderText("Incoming call");
                invites.put(account,new Invite(id,dialog));dialog.setOnHidden(e->{Invite current=invites.remove(account);if(current==null||!current.id().equals(id)||!account.online())return;
                    if(dialog.getResult()==accept)request(account,JsonCodec.object("CALL_JOIN").put("callId",id),id);else account.operation(JsonCodec.object("CALL_LEAVE").put("callId",id));});dialog.show();
            }
            case "CALL_STATE" -> {latest.put(account,event);Live call=live.get(account);if(call!=null&&call.id.equals(id))call.state(event);
                Invite invitation=invites.get(account);if(invitation!=null&&invitation.id().equals(id)&&event.path("participants").has(account.name())){invites.remove(account);invitation.dialog().close();}}
            case "CALL_RECORD_REQUEST" -> {Live call=live.get(account);if(call!=null&&call.id.equals(id))call.askConsent(event);}
            case "CALL_RECORD_SAVED" -> account.notice(event.path("saved").asBoolean()?"Server recording archive saved: "+event.path("recordingId").asText():"Recording archive could not be saved");
            case "CALL_RECORD_STATE" -> {Live call=live.get(account);if(call!=null&&call.id.equals(id))call.recordState(event);}
            case "CALL_ENDED" -> {
                Live call=live.get(account);Invite invite=invites.get(account);
                if(call!=null&&call.id.equals(id)){live.remove(account);call.dispose();}
                if(invite!=null&&invite.id().equals(id)){invites.remove(account);invite.dialog().close();}
                if(starting.containsKey(account)&&id.equals(starting.get(account)))starting.remove(account);
                latest.remove(account);
            }
        }
    }
    /** Closes the account's call UI and sends a leave request when signal is true. */
    private void stop(AccountContext account,boolean signal){
        starting.remove(account);latest.remove(account);Invite invite=invites.remove(account);if(invite!=null)invite.dialog().close();
        Live call=live.remove(account);if(call!=null){call.dispose();if(signal&&account.online())account.operation(JsonCodec.object("CALL_LEAVE").put("callId",call.id));}
    }
    /** Closes live calls and invitations and discards pending call state. */
    @Override public void close(){closed=true;for(var account:List.copyOf(live.keySet()))stop(account,true);for(var account:List.copyOf(invites.keySet()))stop(account,false);starting.clear();latest.clear();}
    private final class Live {
        final AccountContext account;final String id;final UUID endpoint;final Stage stage=new Stage();final Preferences prefs;
        final Label networkStats=new Label("UDP metrics: waiting…");
        final Label recordStatus=new Label("Not recording");final Button requestRecord=new Button("Request recording"),stopRecord=new Button("Stop / revoke consent");
        Alert consentDialog;
        final Label status=new Label("Connecting media…"), participants=new Label("Waiting for participants…"), micStatus=new Label("Off"), speakerStatus=new Label("Not ready"), cameraStatus=new Label("Off"), discovery=new Label("Scanning devices…");
        final FlowPane images=new FlowPane(12,12);double mediaWidth=480,mediaHeight=400;final CheckBox mic=new CheckBox("Microphone"),camera=new CheckBox("Camera"),mirror=new CheckBox("Mirror outgoing video");
        final CheckBox adaptive=new CheckBox("Adapt quality to network"),receiveVideo=new CheckBox("Receive video");
        final ComboBox<String> quality=new ComboBox<>();final ComboBox<Integer> rotation=new ComboBox<>();
        final ComboBox<MediaDevices.AudioDevice> microphones=new ComboBox<>(),speakers=new ComboBox<>();final ComboBox<MediaDevices.CameraDevice> cameras=new ComboBox<>();
        final Button refresh=new Button("Refresh devices"),retrySpeaker=new Button("Retry output");
        final Map<UUID,Tile> tiles=new LinkedHashMap<>();final Map<UUID,String> names=new LinkedHashMap<>();final Map<UUID,byte[]> pending=new ConcurrentHashMap<>();final AtomicBoolean posted=new AtomicBoolean();
        final Timeline expiry=new Timeline(new KeyFrame(Duration.millis(500),e->expire()));
        volatile MediaClient client;volatile boolean disposed;boolean updating,scanning,inventoryReady;long lastScan;final boolean video;
        final class Tile {
            final VBox box=new VBox(5);final ImageView image=new ImageView();final StackPane surface;final Label label=new Label(),placeholder=new Label("Camera off / waiting for video");long last;
            /** Builds a participant tile with a name label and an empty video surface. */
            Tile(String name){image.setFitWidth(240);image.setFitHeight(180);image.setPreserveRatio(true);surface=new StackPane(image,placeholder);surface.setPrefSize(240,video?180:90);surface.setMinSize(240,video?180:90);surface.getStyleClass().add("call-video-surface");placeholder.getStyleClass().add("call-placeholder");placeholder.setWrapText(true);label.setText(name);label.getStyleClass().add("call-participant");box.getChildren().addAll(surface,label);box.setAlignment(Pos.CENTER);box.getStyleClass().add("call-tile");}
            /** Fits the tile and its video surface to the requested width and height. */
            void size(double width,double height){box.setMinWidth(width+18);box.setPrefWidth(width+18);box.setMaxWidth(width+18);surface.setMinSize(width,height);surface.setPrefSize(width,height);surface.setMaxSize(width,height);image.setFitWidth(width);image.setFitHeight(height);}
            /** Drops the last frame and restores the placeholder until video resumes. */
            void clear(){image.setImage(null);placeholder.setVisible(true);last=0;}
        }
        /** Builds the account's call window and media endpoint from the server reply. */
        Live(AccountContext account,JsonNode reply){
            this.account=account;id=reply.path("callId").asText();endpoint=UUID.fromString(reply.path("endpoint").asText());video="VIDEO".equals(reply.path("media").asText());prefs=preferences.computeIfAbsent(account,a->new Preferences());
            stage.setTitle("Leafgram — "+account.name()+" — "+(video?"Video":"Audio")+" call");if(owner.get()!=null)stage.initOwner(owner.get());
            quality.getItems().addAll("Normal (320×240)","Low (160×120)");quality.getSelectionModel().select(prefs.quality);
            rotation.getItems().addAll(0,90,180,270);rotation.setValue(prefs.rotation);mirror.setSelected(prefs.mirror);
            for(var combo:List.of(microphones,speakers,cameras,quality,rotation)){combo.setMaxWidth(Double.MAX_VALUE);combo.setPrefWidth(280);combo.setTooltip(new Tooltip(Objects.toString(combo.getValue(),"")));combo.valueProperty().addListener((o,b,a)->combo.getTooltip().setText(Objects.toString(a,"")));}
            var title=new Label((video?"Video":"Audio")+" call · "+account.name());title.getStyleClass().add("call-title");
            var header=new VBox(5,title,participants,status);header.getStyleClass().add("call-header");
            for(var l:List.of(status,participants,micStatus,speakerStatus,cameraStatus,discovery)){l.setWrapText(true);l.getStyleClass().add("call-status");}
            var hang=new Button("Leave call");hang.getStyleClass().add("call-danger");hang.setOnAction(e->stop(account,true));
            var end=new Button("End for everyone");end.getStyleClass().add("call-danger");end.setVisible(account.name().equals(reply.path("initiator").asText()));end.managedProperty().bind(end.visibleProperty());
            end.setOnAction(e->{account.operation(JsonCodec.object("CALL_END").put("callId",id));stop(account,false);});
            refresh.getStyleClass().add("secondary-button");retrySpeaker.getStyleClass().add("secondary-button");
            refresh.setOnAction(e->scan());retrySpeaker.setOnAction(e->applySpeaker());
            var audioPanel=new VBox(8,new Label("Audio devices"),mic,microphones,micStatus,new Label("Playback output"),speakers,speakerStatus,retrySpeaker);audioPanel.getStyleClass().add("call-controls");
            var details=new Button("Camera diagnostics");details.getStyleClass().add("call-details");details.visibleProperty().bind(cameraStatus.tooltipProperty().isNotNull());details.managedProperty().bind(details.visibleProperty());details.setOnAction(e->{var tip=cameraStatus.getTooltip();if(tip!=null){var dialog=new Alert(Alert.AlertType.INFORMATION,tip.getText());dialog.initOwner(stage);dialog.setHeaderText("FFmpeg diagnostics");dialog.show();}});
            var videoPanel=new VBox(8,new Label("Video devices"),camera,cameras,cameraStatus,details,new Label("Quality"),quality,new Label("Rotation (degrees)"),rotation,mirror);videoPanel.getStyleClass().add("call-controls");videoPanel.setVisible(video);videoPanel.setManaged(video);
            adaptive.setSelected(false);receiveVideo.setSelected(true);receiveVideo.setVisible(video);receiveVideo.setManaged(video);
            adaptive.setOnAction(e->{if(client!=null)client.adaptive(adaptive.isSelected());});receiveVideo.setOnAction(e->{if(client!=null)client.receiveVideo(receiveVideo.isSelected());});
            networkStats.setWrapText(true);var settings=new VBox(10,audioPanel,videoPanel,adaptive,receiveVideo,refresh,discovery,networkStats);settings.setPrefWidth(340);settings.setMinWidth(0);
            var settingsScroll=new ScrollPane(settings);settingsScroll.setFitToWidth(true);settingsScroll.setPrefWidth(350);settingsScroll.getStyleClass().add("call-scroll");
            images.setAlignment(Pos.CENTER);images.setPrefWrapLength(510);
            var mediaScroll=new ScrollPane(images);mediaScroll.setFitToWidth(true);mediaScroll.setFitToHeight(true);mediaScroll.getStyleClass().add("call-scroll");mediaScroll.viewportBoundsProperty().addListener((o,b,a)->{mediaWidth=a.getWidth();mediaHeight=a.getHeight();layoutTiles();});
            var split=new SplitPane(mediaScroll,settingsScroll);split.setDividerPositions(0.61);VBox.setVgrow(split,Priority.ALWAYS);
            requestRecord.setOnAction(e->{requestRecord.setDisable(true);account.operation(JsonCodec.object("CALL_RECORD_REQUEST").put("callId",id)).whenComplete((r,error)->{if(error!=null){requestRecord.setDisable(false);recordStatus.setText(UiText.describe(error));}});});
            stopRecord.setDisable(true);stopRecord.setOnAction(e->account.operation(JsonCodec.object("CALL_RECORD_STOP").put("callId",id)).whenComplete((r,error)->{if(error!=null)recordStatus.setText(UiText.describe(error));}));
            var footer=new FlowPane(10,8,recordStatus,requestRecord,stopRecord,hang,end);footer.setAlignment(Pos.CENTER_RIGHT);footer.getStyleClass().add("call-footer");
            var root=new VBox(12,header,split,footer);root.getStyleClass().addAll("app-root","call-root");root.setPadding(new Insets(14));var scene=new Scene(root,video?900:740,650);scene.getStylesheets().add(Objects.requireNonNull(CallWindows.class.getResource("style.css")).toExternalForm());stage.setScene(scene);stage.setMinWidth(540);stage.setMinHeight(440);
            stage.setOnCloseRequest(e->{e.consume();stop(account,true);});stage.focusedProperty().addListener((o,b,a)->{if(a&&System.nanoTime()-lastScan>10_000_000_000L)scan();});
            names.put(endpoint,account.name()+" (you)");updateTiles();enableControls();stage.show();expiry.setCycleCount(Timeline.INDEFINITE);expiry.play();
            mic.selectedProperty().addListener((o,b,a)->{if(!updating)applyMic();});camera.selectedProperty().addListener((o,b,a)->{if(!updating)applyCamera();});
            microphones.valueProperty().addListener((o,b,a)->{if(!updating&&a!=null){prefs.mic=a.label();if(mic.isSelected())applyMic();}});
            speakers.valueProperty().addListener((o,b,a)->{if(!updating&&a!=null){prefs.speaker=a.label();applySpeaker();}});
            cameras.valueProperty().addListener((o,b,a)->{if(!updating&&a!=null){prefs.camera=a.input();if(camera.isSelected())applyCamera();}});
            quality.valueProperty().addListener((o,b,a)->{if(!updating){prefs.quality=quality.getSelectionModel().getSelectedIndex();if(camera.isSelected())applyCamera();}});
            rotation.valueProperty().addListener((o,b,a)->{if(!updating&&a!=null){prefs.rotation=a;if(camera.isSelected())applyCamera();}});
            mirror.selectedProperty().addListener((o,b,a)->{if(!updating){prefs.mirror=a;if(camera.isSelected())applyCamera();}});
            scan();Thread.ofVirtual().name("open-media-"+account.name()).start(()->{
                byte[] up=null,down=null;
                try{up=HexFormat.of().parseHex(reply.path("up").asText());down=HexFormat.of().parseHex(reply.path("down").asText());
                    var opened=new MediaClient(host,reply.path("port").asInt(),UUID.fromString(id),endpoint,up,down,
                        message->Platform.runLater(()->{if(!disposed)status.setText(message);}),this::image,event->Platform.runLater(()->deviceEvent(event)));
                    Platform.runLater(()->{if(disposed){Thread.ofVirtual().start(opened::close);return;}client=opened;opened.adaptive(adaptive.isSelected());opened.receiveVideo(receiveVideo.isSelected());enableControls();if(inventoryReady)applySpeaker();});
                }catch(Exception ex){Platform.runLater(()->{if(!disposed)status.setText("Media unavailable. Check network and relay configuration.");});}
                finally{if(up!=null)Arrays.fill(up,(byte)0);if(down!=null)Arrays.fill(down,(byte)0);}
            });
        }
        /** Enables controls according to client readiness and available devices. */
        void enableControls(){boolean ready=client!=null&&inventoryReady;mic.setDisable(!ready||microphones.getValue()==null);microphones.setDisable(!ready);speakers.setDisable(!ready);retrySpeaker.setDisable(!ready||speakers.getValue()==null);camera.setDisable(!ready||!video||cameras.getValue()==null);cameras.setDisable(!ready||!video);quality.setDisable(!ready||!video);rotation.setDisable(!ready||!video);mirror.setDisable(!ready||!video);refresh.setDisable(scanning);}
        /** Starts one background device scan and disables refresh until it completes. */
        void scan(){if(scanning||disposed)return;scanning=true;lastScan=System.nanoTime();refresh.setDisable(true);discovery.setText("Scanning devices…");Thread.ofVirtual().start(()->{try{var inventory=MediaDevices.discover(video);Platform.runLater(()->installInventory(inventory));}catch(Exception ex){Platform.runLater(()->{if(!disposed){scanning=false;discovery.setText("Device scan failed. Retry.");enableControls();}});}});}
        /** Replaces combo choices with values and selects the first preferred match or first available item. */
        <T> void fill(ComboBox<T> combo,List<T> values,java.util.function.Predicate<T> preferred){combo.getItems().setAll(values);combo.setValue(values.stream().filter(preferred).findFirst().orElse(values.isEmpty()?null:values.getFirst()));}
        /** Applies the inventory data and pauses active inputs whose selected device changed. */
        void installInventory(MediaDevices.Inventory data){if(disposed)return;var oldMic=microphones.getValue();var oldOut=speakers.getValue();var oldCam=cameras.getValue();updating=true;
            fill(microphones,data.microphones(),d->d.label().equals(prefs.mic));fill(speakers,data.speakers(),d->d.label().equals(prefs.speaker));
            String override=System.getenv("PMS_CAMERA_DEVICE");String preferred=prefs.camera.isEmpty()?Objects.toString(override,""):prefs.camera;
            fill(cameras,data.cameras(),d->d.input().equals(preferred));if(microphones.getValue()!=null)prefs.mic=microphones.getValue().label();if(speakers.getValue()!=null)prefs.speaker=speakers.getValue().label();if(cameras.getValue()!=null)prefs.camera=cameras.getValue().input();updating=false;boolean first=!inventoryReady;inventoryReady=true;scanning=false;discovery.setText(data.cameraStatus());enableControls();
            if(mic.isSelected()&&!sameAudio(oldMic,microphones.getValue())){uncheck(mic);applyMic();micStatus.setText("Input changed. Enable microphone to resume.");}
            if(camera.isSelected()&&!Objects.equals(oldCam,cameras.getValue())){uncheck(camera);applyCamera();cameraStatus.setText("Camera changed. Enable it to resume.");}
            if(first||!sameAudio(oldOut,speakers.getValue()))applySpeaker();
        }
        /** Compares audio devices a and b by identity or display label. */
        boolean sameAudio(MediaDevices.AudioDevice a,MediaDevices.AudioDevice b){return a==b||(a!=null&&b!=null&&a.label().equals(b.label()));}
        /** Clears the control's selection without invoking the normal device-change action. */
        void uncheck(CheckBox control){updating=true;control.setSelected(false);updating=false;}
        /** Applies the selected microphone or disables capture when the toggle is off. */
        void applyMic(){var c=client;if(c==null)return;var device=mic.isSelected()?microphones.getValue():null;micStatus.setText(device==null?"Releasing microphone…":"Opening microphone…");c.microphone(device);}
        /** Opens the selected audio output after device discovery completes. */
        void applySpeaker(){var c=client;if(c==null||!inventoryReady)return;speakerStatus.setText("Opening output…");c.speaker(speakers.getValue());}
        /** Applies the selected camera or stops video capture when disabled. */
        void applyCamera(){var c=client;if(c==null)return;var device=camera.isSelected()?cameras.getValue():null;cameraStatus.setTooltip(null);cameraStatus.setText(device==null?"Releasing camera…":"Opening camera…");pending.remove(endpoint);var tile=tiles.get(endpoint);if(tile!=null)tile.clear();c.camera(device,quality.getSelectionModel().getSelectedIndex()==1,Objects.requireNonNullElse(rotation.getValue(),0),mirror.isSelected());}
        /** Updates device status from event only if its revision still matches the live client. */
        void deviceEvent(MediaClient.DeviceEvent event){var c=client;if(disposed||c==null||c.revision(event.device())!=event.state().revision())return;var state=event.state();switch(event.device()){
            case MICROPHONE -> {micStatus.setText(state.message());if(state.phase()==DeviceWorker.Phase.FAILED)uncheck(mic);}
            case SPEAKER -> speakerStatus.setText(state.message());
            case CAMERA -> {String detail=state.message();int separator=detail.indexOf(" FFmpeg:");cameraStatus.setText(separator<0?detail:detail.substring(0,separator));cameraStatus.setTooltip(separator<0?null:new Tooltip(detail.substring(separator+1)));if(state.phase()==DeviceWorker.Phase.FAILED){uncheck(camera);pending.remove(endpoint);var tile=tiles.get(endpoint);if(tile!=null)tile.clear();}}
        }}
        /** Prompts for recording consent in response to the request event. */
        void askConsent(JsonNode event){
            if(disposed||consentDialog!=null)return;requestRecord.setDisable(true);stopRecord.setDisable(false);recordStatus.setText("Waiting for everyone’s explicit consent");
            var yes=new ButtonType("I consent to recording",ButtonBar.ButtonData.OK_DONE);var no=new ButtonType("Do not record",ButtonBar.ButtonData.CANCEL_CLOSE);
            var dialog=new Alert(Alert.AlertType.CONFIRMATION,event.path("requester").asText()+" requests audio/video recording on the server. All participants must consent. You can revoke at any time. The server operator can access the private recording archive.",yes,no);
            consentDialog=dialog;dialog.initOwner(stage);dialog.setHeaderText("Recording requires your consent");dialog.setOnHidden(e->{if(consentDialog!=dialog||disposed)return;consentDialog=null;
                account.operation(JsonCodec.object("CALL_RECORD_CONSENT").put("callId",id).put("consentId",event.path("consentId").asText()).put("allow",dialog.getResult()==yes)).whenComplete((r,error)->{if(error!=null)recordStatus.setText(UiText.describe(error));});});dialog.show();
        }
        /** Updates recording actions and status from the server event. */
        void recordState(JsonNode event){boolean active=event.path("active").asBoolean();requestRecord.setDisable(active);stopRecord.setDisable(!active);
            if(consentDialog!=null){var dialog=consentDialog;consentDialog=null;dialog.close();}
            recordStatus.setText(active?"RECORDING — consented by everyone":"Not recording · "+event.path("reason").asText()+" · "+event.path("recordingId").asText());
        }
        /** Rebuilds endpoint names and the participant list from the call event. */
        void state(JsonNode event){names.clear();names.put(endpoint,account.name()+" (you)");var roster=new ArrayList<String>();event.path("participants").fields().forEachRemaining(e->{roster.add(e.getKey());try{UUID key=UUID.fromString(e.getValue().asText());if(!key.equals(endpoint))names.put(key,e.getKey());}catch(IllegalArgumentException ignored){}});participants.setText("Participants ("+roster.size()+"): "+String.join(", ",roster));updateTiles();}
        /** Removes departed participants' tiles and adds tiles for new endpoints. */
        void updateTiles(){for(UUID key:List.copyOf(tiles.keySet()))if(!names.containsKey(key)){images.getChildren().remove(tiles.remove(key).box);pending.remove(key);}for(var entry:names.entrySet()){Tile tile=tiles.computeIfAbsent(entry.getKey(),key->{var t=new Tile(entry.getValue());if(!video)t.placeholder.setText("Audio participant");images.getChildren().add(t.box);return t;});tile.label.setText(entry.getValue());}layoutTiles();}
        /** Chooses tile dimensions and columns from the participant count and available width. */
        void layoutTiles(){int count=Math.max(1,tiles.size());double available=Math.max(180,mediaWidth-24);int columns=Math.min(count,Math.max(1,(int)((available+12)/240)));int rows=(count+columns-1)/columns;double width=Math.max(140,(available-12*(columns-1))/columns-20);double height=video?Math.max(100,Math.min(width*0.75,(mediaHeight-12*(rows-1))/rows-42)):Math.max(70,Math.min(150,(mediaHeight-12*(rows-1))/rows-42));images.setPrefWrapLength(available);for(var tile:tiles.values())tile.size(width,height);}
        /** Keeps the latest JPEG for source and schedules a single pending UI repaint. */
        void image(UUID source,byte[] jpeg){if(disposed||!video)return;pending.put(source,jpeg);if(posted.compareAndSet(false,true))Platform.runLater(this::paint);}
        /** Displays queued participant frames and reschedules if new frames arrived during painting. */
        void paint(){if(disposed){pending.clear();posted.set(false);return;}for(var key:List.copyOf(pending.keySet())){byte[] bytes=pending.remove(key);if(bytes==null||key.equals(endpoint)&&!camera.isSelected())continue;var tile=tiles.get(key);if(tile==null)continue;var image=new Image(new ByteArrayInputStream(bytes),0,0,true,true);if(!image.isError()){tile.image.setImage(image);tile.placeholder.setVisible(false);tile.last=System.nanoTime();}}posted.set(false);if(!pending.isEmpty()&&posted.compareAndSet(false,true))Platform.runLater(this::paint);}
        /** Formats the media epoch and packet counter snapshot e for diagnostics. */
        private String epochText(MediaClient.EpochDiagnostics e){
            return "\nTX epoch: "+(e.txEpoch()<0?"—":Long.toString(e.txEpoch()))+" · counter: "+e.txCounter()
                +"\nRX epoch: "+(e.rxEpoch()<0?"—":Long.toString(e.rxEpoch()))+" · counter: "+e.rxCounter();
        }
        /** Refreshes network statistics and clears stale video frames. */
        void expire(){var media=client;if(media!=null){var stats=media.metrics();networkStats.setText(String.format(Locale.ROOT,"Relay RTT: %s ms · down loss (estimated): %.2f%%\nAverage UDP RX %.1f / TX %.1f kbit/s",stats.rttMs()<0?"—":String.format(Locale.ROOT,"%.1f",stats.rttMs()),stats.lossPercent(),stats.rxKbps(),stats.txKbps())+(media.reducedQuality()?" · adaptive low":"")+epochText(media.epochDiagnostics()));}long now=System.nanoTime();for(var tile:tiles.values())if(tile.last!=0&&now-tile.last>2_500_000_000L)tile.clear();}
        /** Closes the consent prompt, timers, media devices and window once. */
        void dispose(){if(disposed)return;disposed=true;if(consentDialog!=null){var dialog=consentDialog;consentDialog=null;dialog.close();}expiry.stop();stage.hide();var c=client;if(c!=null)Thread.ofVirtual().start(c::close);pending.clear();tiles.clear();}
    }
}
