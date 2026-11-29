package labnet.fx;

import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.beans.binding.Bindings;
import javafx.stage.Window;
import javafx.util.StringConverter;
import labnet.fx.model.AccountContext;
import labnet.protocol.JsonCodec;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import java.util.function.*;

/** Account-scoped asynchronous management views; no raw protocol output. */
final class ConversationActions {
    private static ObjectNode req(String op) { return JsonCodec.object(op); }
    private static ObjectNode user(String op,String name) { return req(op).put("username",name); }
    private static String text(JsonNode n,String k) { return n.path(k).asText(""); }
    private static String human(String s) { return s.isBlank()?"":s.substring(0,1).toUpperCase(Locale.ROOT)+s.substring(1).toLowerCase(Locale.ROOT); }
    private static Button button(String name,Runnable action) {
        var b=new Button(name);
        String style=Set.of("Open chat","Search","Save profile","Accept","New group","New category","Add member","Unblock").contains(name)?"management-primary":
                Set.of("Decline","Remove","Block","Delete","Delete group","Clear profile data","Cancel request","Leave group","Transfer ownership").contains(name)?"management-danger":"management-secondary";
        b.getStyleClass().addAll("management-button",style); b.setMaxWidth(Double.MAX_VALUE); b.setOnAction(e->action.run()); return b;
    }
    private static Label label(String value) { var l=new Label(value); l.setWrapText(true); return l; }
    private static final class View {
        final AccountContext account; final Dialog<Void> dialog=new Dialog<>(); final VBox body=new VBox(12); final Label status=label("");
        boolean busy;
        View(AccountContext a,Window owner,String title,String subtitle) {
            account=a; dialog.setTitle(title+" | PMS Chat"); dialog.initOwner(owner); dialog.setResizable(true);
            var pane=dialog.getDialogPane(); pane.getStyleClass().addAll("auth-dialog","management-dialog"); pane.getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
            pane.setPrefWidth(650); body.setPadding(new Insets(0));
            var heading=label(title); heading.getStyleClass().add("auth-title"); var sub=label(subtitle+"  •  "+a.name()); sub.getStyleClass().add("auth-subtitle");
            status.getStyleClass().add("muted-label"); status.setMinHeight(28);
            var content=new VBox(12,heading,sub,body); content.setPadding(new Insets(20));
            var scroll=new ScrollPane(content); scroll.setFitToWidth(true); scroll.setPrefViewportHeight(570); scroll.setPrefViewportWidth(620); scroll.getStyleClass().add("management-scroll"); scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            var container=new VBox(0,scroll,status);VBox.setVgrow(scroll,Priority.ALWAYS);status.setPadding(new Insets(6,20,8,20));
            pane.setContent(container); pane.getButtonTypes().add(ButtonType.CLOSE);
            styleDialogButtons(pane);
        }
        void call(ObjectNode request,Consumer<JsonNode> done) {
            if(busy || !account.online()) { status.setText(busy?"Please wait for the current action.":"Sign in first."); return; }
            busy=true; body.setDisable(true); status.setText("Working…");
            account.operation(request).whenComplete((reply,err)-> {
                busy=false; body.setDisable(false);
                if(!dialog.isShowing()) return;
                if(err!=null) { status.setText(UiText.describe(err)); return; }
                status.setText(""); done.accept(reply);
            });
        }
        void mutate(ObjectNode request,Runnable done) { call(request,r->{account.refreshUsers();status.setText("Changes saved.");done.run();}); }
        void open(String name) { call(user("PRIVATE_OPEN",name),r->{account.openChat(r.path("chatId").asLong());dialog.close();}); }
        void show(Runnable first) { dialog.setOnShown(e->first.run());dialog.show(); }
        Window window(){return dialog.getDialogPane().getScene().getWindow();}
    }
    private static ListView<JsonNode> list(Function<JsonNode,String> renderer) {
        var list=new ListView<JsonNode>(); list.setPrefHeight(235); list.getStyleClass().add("management-list"); list.setPlaceholder(label("Nothing to show yet"));
        list.setCellFactory(v->new ListCell<>() { @Override protected void updateItem(JsonNode n,boolean empty){super.updateItem(n,empty);setText(empty||n==null?null:renderer.apply(n));} });
        return list;
    }
    private static void fill(ListView<JsonNode> list,JsonNode reply){var rows=new ArrayList<JsonNode>();reply.path("items").forEach(rows::add);list.getItems().setAll(rows);}
    private static void selected(View v,ListView<JsonNode> list,Consumer<JsonNode> action){var n=list.getSelectionModel().getSelectedItem();if(n==null)v.status.setText("Select an item first.");else action.accept(n);}
    private static VBox section(String title,Button... bs){
        var heading=label(title); heading.getStyleClass().add("management-section-title");
        var grid=new GridPane(); grid.setHgap(10); grid.setVgap(10);
        for(int i=0;i<2;i++){var col=new ColumnConstraints();col.setPercentWidth(50);col.setHgrow(Priority.ALWAYS);grid.getColumnConstraints().add(col);}
        for(int i=0;i<bs.length;i++){grid.add(bs[i],i%2,i/2);GridPane.setFillWidth(bs[i],true);}
        if(bs.length==1)GridPane.setColumnSpan(bs[0],2);
        var box=new VBox(10,heading,grid);box.getStyleClass().add("management-section");return box;
    }
    private static void styleDialogButtons(DialogPane pane){
        for(var type:pane.getButtonTypes()){
            var node=pane.lookupButton(type);
            if(node!=null)node.getStyleClass().addAll("management-button",type.getButtonData()==ButtonBar.ButtonData.OK_DONE?"management-primary":"management-secondary");
        }
    }
    private static void selectionRequired(ListView<JsonNode> l,Button... buttons){
        for(var button:buttons)button.disableProperty().bind(l.getSelectionModel().selectedItemProperty().isNull());
    }
    private static TextField field(String prompt){var t=new TextField();t.setPromptText(prompt);return t;}
    private static void input(View v,String title,String initial,Consumer<String> done){
        var d=new Dialog<String>(); d.initOwner(v.window());d.setTitle(title);d.setResizable(true);var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");p.getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
        var t=field(title);t.setText(initial);var form=new VBox(10,label(title),t);form.getStyleClass().add("management-form");p.setContent(form);p.setPrefWidth(430);var save=new ButtonType("Save",ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(save,ButtonType.CANCEL);styleDialogButtons(p);p.lookupButton(save).disableProperty().bind(t.textProperty().isEmpty());d.setResultConverter(b->b==save?t.getText().strip():null);d.showAndWait().ifPresent(done);
    }
    static boolean confirm(Window owner,String title,String explanation,String action){
        var d=new Dialog<ButtonType>(); d.initOwner(owner);d.setTitle(title+" | PMS Chat");
        var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");p.getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
        var h=label(title);h.getStyleClass().add("auth-title");var content=new VBox(12,h,label(explanation));content.getStyleClass().add("management-form");p.setContent(content);p.setPrefWidth(440);
        var yes=new ButtonType(action,ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(ButtonType.CANCEL,yes);styleDialogButtons(p);
        p.lookupButton(yes).getStyleClass().remove("management-primary");p.lookupButton(yes).getStyleClass().add("management-danger");
        ((Button)p.lookupButton(yes)).setDefaultButton(false);((Button)p.lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        return d.showAndWait().filter(b->b==yes).isPresent();
    }
    private static void choose(View v,String title,List<JsonNode> options,Function<JsonNode,String> render,Consumer<JsonNode> done){
        if(options.isEmpty()){v.status.setText("No eligible items.");return;}
        var d=new Dialog<JsonNode>();d.initOwner(v.window());d.setTitle(title);d.setResizable(true);var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");p.getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
        var l=list(render);l.getItems().setAll(options);p.setContent(l);p.setPrefWidth(450);var ok=new ButtonType("Select",ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(ok,ButtonType.CANCEL);styleDialogButtons(p);p.lookupButton(ok).disableProperty().bind(l.getSelectionModel().selectedItemProperty().isNull());d.setResultConverter(b->b==ok?l.getSelectionModel().getSelectedItem():null);d.showAndWait().ifPresent(done);
    }
    private static List<JsonNode> items(JsonNode r){var a=new ArrayList<JsonNode>();r.path("items").forEach(a::add);return a;}
    static void find(AccountContext a,Window owner){
        var v=new View(a,owner,"Find people","Search by username to start a conversation or add a contact.");
        var q=field("Enter username");var l=list(n->text(n,"username")+ (n.path("can_open").asBoolean()?"   ·   Chat available":"   ·   Contact required"));
        Runnable search=()->{String value=q.getText().strip();if(!labnet.Frame.validName(value)){v.status.setText("Enter 1–24 letters, digits, underscores or hyphens.");return;}v.call(req("SEARCH_USERS").put("prefix",value),r->fill(l,r));};
        q.setOnAction(e->search.run());var searchButton=button("Search",search);
        var bar=new HBox(10,q,searchButton);bar.setAlignment(Pos.CENTER_LEFT);HBox.setHgrow(q,Priority.ALWAYS);q.setMaxWidth(Double.MAX_VALUE);
        var open=button("Open chat",()->selected(v,l,n->v.open(text(n,"username"))));
        var request=button("Send contact request",()->selected(v,l,n->v.mutate(user("CONTACT_REQUEST",text(n,"username")),search)));
        var view=button("View profile",()->selected(v,l,n->profile(a,v.window(),text(n,"username"),false)));
        open.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!n.path("can_open").asBoolean();},l.getSelectionModel().selectedItemProperty()));
        selectionRequired(l,request,view);
        l.setOnMouseClicked(e->{if(e.getClickCount()==2&&!open.isDisabled())open.fire();});
        var hint=label("Public profiles can receive messages without a contact request.");hint.getStyleClass().add("auth-hint");
        v.body.getChildren().addAll(bar,l,hint,section("Conversation",open,view),section("Connect",request));v.show(q::requestFocus);
    }
    static void contacts(AccountContext a,Window owner){
        var v=new View(a,owner,"Contacts","Manage your contacts and incoming requests.");
        var l=list(n->text(n,"username")+"   ·   "+(text(n,"status").equals("PENDING")?(n.path("outgoing").asBoolean()?"Request sent":"Incoming request"):human(text(n,"status")))+(text(n,"category").isBlank()?"":"   ·   "+text(n,"category")));
        Runnable refresh=()->v.call(req("CONTACTS"),r->fill(l,r));
        Consumer<String> action=op->selected(v,l,n->v.mutate(user(op,text(n,"username")),refresh));
        var open=button("Open chat",()->selected(v,l,n->v.open(text(n,"username"))));
        var view=button("View profile",()->selected(v,l,n->profile(a,v.window(),text(n,"username"),false)));
        var accept=button("Accept",()->action.accept("CONTACT_ACCEPT"));var decline=button("Decline",()->action.accept("CONTACT_DECLINE"));
        var remove=button("Remove",()->selected(v,l,n->{if(confirm(v.window(),"Remove contact or request?","This removes the contact or cancels the request. Existing messages are not deleted.","Remove"))v.mutate(user("CONTACT_REMOVE",text(n,"username")),refresh);}));
        var block=button("Block",()->selected(v,l,n->{if(confirm(v.window(),"Block user?","This removes the contact and prevents private messaging in both directions.","Block"))v.mutate(user("BLOCK",text(n,"username")),refresh);}));
        var cancel=button("Cancel request",()->selected(v,l,n->{if(confirm(v.window(),"Cancel request?","The outgoing request will be removed.","Cancel request"))v.mutate(user("CONTACT_REMOVE",text(n,"username")),refresh);}));
        var move=button("Move to category",()->selected(v,l,n->v.call(req("CATEGORIES"),r->{var options=items(r);options.addFirst(req("OPTION").put("id",0).put("name","No category"));options.add(req("OPTION").put("id",-1).put("name","+ New category"));choose(v,"Choose category",options,x->text(x,"name"),cat->{long id=cat.path("id").asLong();if(id==-1){input(v,"New category","",name->v.call(req("CATEGORY_CREATE").put("name",name),created->moveCategory(v,n,created.path("categoryId").asLong(),refresh)));}else moveCategory(v,n,id,refresh);});})));
        selectionRequired(l,open,view,remove,block);
        var incoming=Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n!=null&&text(n,"status").equals("PENDING")&&!n.path("outgoing").asBoolean();},l.getSelectionModel().selectedItemProperty());
        accept.disableProperty().bind(incoming.not());decline.disableProperty().bind(incoming.not());
        move.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!text(n,"status").equals("ACCEPTED");},l.getSelectionModel().selectedItemProperty()));
        var requests=section("Incoming request",accept,decline);requests.visibleProperty().bind(incoming);requests.managedProperty().bind(incoming);
        var outgoing=Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n!=null&&text(n,"status").equals("PENDING")&&n.path("outgoing").asBoolean();},l.getSelectionModel().selectedItemProperty());
        var sent=section("Outgoing request",cancel);sent.visibleProperty().bind(outgoing);sent.managedProperty().bind(outgoing);
        v.body.getChildren().addAll(l,section("Conversation",open,view),requests,sent,section("Manage selected contact",move,remove,block),section("Contact tools",button("Find people",()->find(a,v.window())),button("Categories",()->categories(a,v.window())),button("Blocked users",()->blocked(a,v.window())),button("Refresh",refresh)));
        l.setOnMouseClicked(e->{if(e.getClickCount()==2&&!open.isDisabled())open.fire();});v.show(refresh);
    }
    private static void moveCategory(View v,JsonNode contact,long id,Runnable refresh){
        var request=user("CATEGORY_MOVE",text(contact,"username"));if(id==0)request.putNull("categoryId");else request.put("categoryId",id);v.mutate(request,refresh);
    }
    private static void blocked(AccountContext a,Window owner){var v=new View(a,owner,"Blocked users","Manage blocked contacts.");var l=list(n->text(n,"username"));Runnable refresh=()->v.call(req("BLOCKS"),r->fill(l,r));v.body.getChildren().addAll(l,section("Blocked contact",button("Unblock",()->selected(v,l,n->v.mutate(user("UNBLOCK",text(n,"username")),refresh))),button("Refresh",refresh)));v.show(refresh);}
    private static void categories(AccountContext a,Window owner){var v=new View(a,owner,"Contact categories","Organize your contact list.");var l=list(n->text(n,"name"));Runnable refresh=()->v.call(req("CATEGORIES"),r->fill(l,r));v.body.getChildren().addAll(l,section("Category actions",button("New category",()->input(v,"Category name","",n->v.mutate(req("CATEGORY_CREATE").put("name",n),refresh))),button("Rename",()->selected(v,l,n->input(v,"Category name",text(n,"name"),name->v.mutate(req("CATEGORY_RENAME").put("categoryId",n.path("id").asLong()).put("name",name),refresh)))),button("Delete",()->selected(v,l,n->{if(confirm(v.window(),"Delete category?","Contacts in this category will become uncategorized. Contacts and messages remain.","Delete"))v.mutate(req("CATEGORY_DELETE").put("categoryId",n.path("id").asLong()),refresh);}))));v.show(refresh);}
    static void groups(AccountContext a,Window owner){
        var v=new View(a,owner,"Groups","Create a group or select an existing one.");var l=list(n->text(n,"title")+"   ·   "+human(text(n,"role")));
        Runnable refresh=()->v.call(req("CHAT_LIST"),r->{l.getItems().setAll(items(r).stream().filter(n->text(n,"type").equals("GROUP")&&!n.path("is_system").asBoolean()).toList());});
        var remove=button("Delete group",()->selected(v,l,n->{if(confirm(v.window(),"Delete group?","This permanently deletes the group and its message history for all members.","Delete group"))v.mutate(req("GROUP_DELETE").put("chatId",n.path("id").asLong()),refresh);}));
        remove.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!text(n,"role").equals("OWNER");},l.getSelectionModel().selectedItemProperty()));
        v.body.getChildren().addAll(l,section("Conversations",button("New group",()->groupForm(v,null,refresh)),button("Open chat",()->selected(v,l,n->{a.openChat(n.path("id").asLong());v.dialog.close();}))),section("Manage group",button("Members and roles",()->selected(v,l,n->members(a,v.window(),n))),button("Edit group",()->selected(v,l,n->groupForm(v,n,refresh))),button("Leave group",()->selected(v,l,n->{if(confirm(v.window(),"Leave group?","You will lose access to this group.","Leave group"))v.mutate(req("GROUP_LEAVE").put("chatId",n.path("id").asLong()),refresh);})),button("Refresh",refresh)),section("Owner actions",remove));v.show(refresh);
    }
    private static void groupForm(View v,JsonNode group,Runnable refresh){
        var d=new Dialog<ObjectNode>();d.initOwner(v.window());d.setTitle(group==null?"New group":"Edit group");d.setResizable(true);var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");p.getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
        var name=field("Group name");var desc=new TextArea();desc.setPromptText("Description (optional)");desc.setPrefRowCount(3);if(group!=null){name.setText(text(group,"title"));desc.setText(text(group,"description"));}var form=new VBox(10,label("Group name"),name,label("Description"),desc);form.getStyleClass().add("management-form");p.setContent(form);p.setPrefWidth(460);var save=new ButtonType("Save",ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(save,ButtonType.CANCEL);styleDialogButtons(p);p.lookupButton(save).disableProperty().bind(name.textProperty().isEmpty());
        d.setResultConverter(b->{if(b!=save)return null;var n=req(group==null?"GROUP_CREATE":"GROUP_EDIT").put("title",name.getText().strip());if(!desc.getText().isBlank())n.put("description",desc.getText().strip());if(group!=null)n.put("chatId",group.path("id").asLong());return n;});d.showAndWait().ifPresent(n->v.call(n,r->{v.account.refreshUsers();if(group==null){v.account.openChat(r.path("chatId").asLong());v.dialog.close();}else refresh.run();}));
    }
    private static void members(AccountContext a,Window owner,JsonNode group){
        long id=group.path("id").asLong();var v=new View(a,owner,"Group members",text(group,"title"));var l=list(n->text(n,"username")+"   ·   "+human(text(n,"role")));Runnable refresh=()->v.call(req("GROUP_MEMBERS").put("chatId",id),r->fill(l,r));
        Consumer<String> action=op->selected(v,l,n->v.mutate(user(op,text(n,"username")).put("chatId",id),refresh));
        v.body.getChildren().addAll(l,section("Membership",button("Add member",()->v.call(req("CONTACTS"),r->choose(v,"Choose contact",items(r).stream().filter(n->text(n,"status").equals("ACCEPTED")).toList(),n->text(n,"username"),n->v.mutate(user("GROUP_ADD",text(n,"username")).put("chatId",id),refresh)))),button("Remove",()->selected(v,l,n->{if(confirm(v.window(),"Remove member?","The selected member will lose access to the group.","Remove"))v.mutate(user("GROUP_REMOVE",text(n,"username")).put("chatId",id),refresh);}))),section("Roles and ownership",button("Make admin",()->selected(v,l,n->v.mutate(user("GROUP_ROLE",text(n,"username")).put("chatId",id).put("role","ADMIN"),refresh))),button("Make member",()->selected(v,l,n->v.mutate(user("GROUP_ROLE",text(n,"username")).put("chatId",id).put("role","MEMBER"),refresh))),button("Transfer ownership",()->action.accept("GROUP_TRANSFER")),button("Refresh",refresh)));v.show(refresh);
    }
    private static VBox profileValue(String title,String value){
        var key=label(title);key.getStyleClass().add("auth-hint");var data=label(value.isBlank()?"Not provided":value);data.getStyleClass().add("profile-value");return new VBox(4,key,data);
    }
    static void profile(AccountContext a,Window owner,String username,boolean edit){
        var v=new View(a,owner,edit?"My profile":username,edit?"Edit personal details and privacy":"Profile information");
        if(!edit){
            v.show(()->v.call(user("PROFILE_SUMMARY",username),r->{
                v.body.getChildren().clear();
                if(r.path("can_view").asBoolean()){
                    var n=r.path("profile");var h=label("Personal information");h.getStyleClass().add("management-section-title");
                    var info=new VBox(12,h,profileValue("Name",(text(n,"first_name")+" "+text(n,"last_name")).strip()),profileValue("Email",text(n,"email")),profileValue("Birth date",text(n,"birth_date")),profileValue("About me",text(n,"about")));info.getStyleClass().add("management-section");v.body.getChildren().add(info);
                }else{var restricted=new VBox(8,label("Profile details are private"),label("This user has not shared personal information with you."));restricted.getStyleClass().add("management-section");v.body.getChildren().add(restricted);}
                var open=button("Open chat",()->v.open(username));open.setDisable(!r.path("can_open").asBoolean());
                var request=button("Send contact request",()->v.mutate(user("CONTACT_REQUEST",username),()->{v.dialog.close();}));request.setDisable(!r.path("can_request").asBoolean());
                v.body.getChildren().add(section("Conversation",open,request));
            }));return;
        }
        var first=field("First name");var last=field("Last name");var email=field("Email");var birth=new DatePicker();birth.setPromptText("Select a date");birth.setEditable(false);birth.setMaxWidth(Double.MAX_VALUE);
        var about=new TextArea();about.setPromptText("About me");about.setPrefRowCount(2);about.setWrapText(true);
        var heading=label("Personal information");heading.getStyleClass().add("management-section-title");
        var fields=new GridPane();fields.setHgap(12);fields.setVgap(10);for(int i=0;i<2;i++){var col=new ColumnConstraints();col.setPercentWidth(50);col.setHgrow(Priority.ALWAYS);fields.getColumnConstraints().add(col);}
        fields.add(new VBox(4,label("First name"),first),0,0);fields.add(new VBox(4,label("Last name"),last),1,0);fields.add(new VBox(4,label("Email"),email),0,1);fields.add(new VBox(4,label("Birth date"),birth),1,1);
        var clearBirth=button("Clear birth date",()->birth.setValue(null));fields.add(clearBirth,1,2);
        var info=new VBox(8,heading,fields,label("About me"),about);info.getStyleClass().add("management-section");
        var visibility=new ToggleGroup();var privacyTitle=label("Profile visibility and messaging");privacyTitle.getStyleClass().add("management-section-title");var privacy=new VBox(8,privacyTitle);privacy.getStyleClass().add("management-section");
        var options=new LinkedHashMap<String,RadioButton>();
        String[][] settings={{"EVERYONE","Everyone","Anyone can see your details and start a chat."},{"CONTACTS","Contacts only","Accepted contacts can see your details and start a chat."},{"NOBODY","Only me","Nobody else can see your details. Accepted contacts can still message you."}};
        for(var setting:settings){var radio=new RadioButton(setting[1]);radio.setUserData(setting[0]);radio.setToggleGroup(visibility);radio.getStyleClass().add("privacy-radio");options.put(setting[0],radio);var hint=label(setting[2]);hint.getStyleClass().add("auth-hint");var option=new VBox(4,radio,hint);option.getStyleClass().add("privacy-option");option.setOnMouseClicked(e->radio.setSelected(true));privacy.getChildren().add(option);}
        privacy.getChildren().add(label("Blocking always prevents private messaging. A public user you contact may reply while public."));
        Consumer<JsonNode> read=n->{first.setText(text(n,"first_name"));last.setText(text(n,"last_name"));email.setText(text(n,"email"));String date=text(n,"birth_date");birth.setValue(date.isBlank()?null:java.time.LocalDate.parse(date));about.setText(text(n,"about"));var choice=options.get(text(n,"profile_visibility"));if(choice!=null)choice.setSelected(true);};
        var saveType=new ButtonType("Save profile",ButtonBar.ButtonData.OK_DONE);var pane=v.dialog.getDialogPane();pane.getButtonTypes().addFirst(saveType);styleDialogButtons(pane);
        var save=(Button)pane.lookupButton(saveType);save.setDisable(true);
        Runnable persist=()->{
            if(visibility.getSelectedToggle()==null){v.status.setText("Choose a visibility setting.");return;}
            String mail=email.getText().strip();if(!mail.isEmpty()&&!mail.matches("[^\\s@]+@[^\\s@]+\\.[^\\s@]+")){v.status.setText("Enter a valid email address or leave it empty.");return;}
            if(birth.getValue()!=null&&birth.getValue().isAfter(java.time.LocalDate.now())){v.status.setText("Birth date cannot be in the future.");return;}
            if(first.getText().length()>64||last.getText().length()>64||mail.length()>254||about.getText().length()>500){v.status.setText("One of the fields is too long.");return;}
            var request=req("PROFILE_UPDATE").put("firstName",first.getText()).put("lastName",last.getText()).put("email",mail).put("birthDate",birth.getValue()==null?"":birth.getValue().toString()).put("about",about.getText()).put("visibility",String.valueOf(visibility.getSelectedToggle().getUserData()));
            if(!a.online()){v.status.setText("Sign in first.");return;}save.setDisable(true);v.call(request,r->{var n=r.path("items").path(0);if(n.isMissingNode()){v.status.setText("Could not verify saved changes.");return;}read.accept(n);v.status.setText("Profile saved — "+((RadioButton)visibility.getSelectedToggle()).getText());a.refreshUsers();});
        };
        // Keep the dialog open on Save and show the persisted values returned by the server.
        save.addEventFilter(javafx.event.ActionEvent.ACTION,e->{e.consume();if(!v.busy)persist.run();});
        var clear=button("Clear profile data",()->{if(confirm(v.window(),"Clear personal information?","All optional profile fields will be cleared when you save. Your account, visibility and chats stay unchanged.","Clear data")){first.clear();last.clear();email.clear();birth.setValue(null);about.clear();v.status.setText("Personal fields cleared. Save profile to apply.");}});
        v.body.getChildren().addAll(info,privacy,section("Personal data",clear));
        // Disable saving during network requests, including initial load and failed saves.
        v.body.disableProperty().addListener((o,old,disabled)->save.setDisable(disabled||visibility.getSelectedToggle()==null));
        v.show(()->v.call(req("PROFILE_GET"),r->{var n=r.path("items").path(0);if(n.isMissingNode()){v.status.setText("Profile unavailable.");return;}read.accept(n);save.setDisable(visibility.getSelectedToggle()==null);}));
    }
    static void show(AccountContext a,ObjectNode request) {
        var owner=javafx.stage.Window.getWindows().stream().filter(javafx.stage.Window::isFocused).findFirst().orElse(null);
        if(owner==null)return;
        var v=new View(a,owner,"Message details","Delivery and read status");
        v.show(()->v.call(request,r->{
            for(var n:r.path("receipts"))v.body.getChildren().add(label(text(n,"username")+" — "+(text(n,"read_at").isBlank()?(text(n,"delivered_at").isBlank()?"Awaiting delivery":"Delivered"):"Read")));
            for(var n:r.path("quotes"))v.body.getChildren().add(label("Quote: "+text(n,"quoted_excerpt")));
            for(var n:r.path("mentions"))v.body.getChildren().add(label("Mention: "+text(n,"username")));
            if(r.path("forwarded").asBoolean())v.body.getChildren().add(label("Forwarded message"));
            if(v.body.getChildren().isEmpty())v.body.getChildren().add(label("No additional details"));
        }));
    }
    static void history(AccountContext account) {
        long chat=account.chatId(account.current()); if(chat==0)return;
        var dialog=new Dialog<Void>(); dialog.setTitle("History — "+account.title(account.current()));
        dialog.setResizable(true); dialog.getDialogPane().getStyleClass().addAll("auth-dialog","management-dialog");
        dialog.getDialogPane().getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
        var area=new TextArea(); area.setEditable(false); area.setWrapText(true); area.setPrefSize(640,420);
        var older=button("Older",()->{}); var newest=button("Newest",()->{});
        var cursor=new long[]{Long.MAX_VALUE};
        var controls=new javafx.scene.layout.HBox(8,older,newest);
        dialog.getDialogPane().setContent(new javafx.scene.layout.VBox(8,area,controls));
        dialog.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);styleDialogButtons(dialog.getDialogPane());
        Runnable load=()-> {
            older.setDisable(true); newest.setDisable(true);
            var request=JsonCodec.object("CHAT_HISTORY").put("chatId",chat).put("limit",20);
            if(cursor[0]!=Long.MAX_VALUE) request.put("beforeMessageId",cursor[0]);
            account.operation(request).whenComplete((page,failed)-> {
                newest.setDisable(false);
                if(!dialog.isShowing())return;
                if(failed!=null){area.setText(UiText.describe(failed));return;}
                var output=new StringBuilder(); long first=Long.MAX_VALUE;
                try {
                    for(var item:page.path("messages")) {
                        var message=JsonCodec.read(item,labnet.protocol.ChatMessage.class);
                        first=Math.min(first,message.messageId());
                        var line=labnet.fx.model.ChatLine.stored(message,account.name());
                        output.append('[').append(line.timeText()).append("] ").append(line.text()).append("\n\n");
                        account.viewedHistory(message);
                    }
                    area.setText(output.length()==0?"No messages":output.toString());
                    cursor[0]=first; older.setDisable(first==Long.MAX_VALUE || !page.path("hasMore").asBoolean());
                } catch(java.io.IOException invalid){area.setText("Invalid history response");}
            });
        };
        older.setOnAction(e->load.run()); newest.setOnAction(e->{cursor[0]=Long.MAX_VALUE;load.run();});
        dialog.setOnShown(e->load.run()); dialog.show();
    }
    static void error(Throwable failure) {
        var dialog=new Dialog<Void>(); dialog.setTitle("Unable to continue | PMS Chat");
        var owner=javafx.stage.Window.getWindows().stream().filter(javafx.stage.Window::isFocused).findFirst().orElse(null);
        if(owner!=null)dialog.initOwner(owner);
        var pane=dialog.getDialogPane(); pane.getStyleClass().addAll("auth-dialog","management-dialog"); pane.getStylesheets().add(ConversationActions.class.getResource("style.css").toExternalForm());
        var title=label("Unable to continue"); title.getStyleClass().add("auth-title");
        var body=new VBox(12,title,label(UiText.describe(failure))); body.setPadding(new Insets(20)); pane.setContent(body); pane.setPrefWidth(460); pane.getButtonTypes().add(ButtonType.CLOSE);styleDialogButtons(pane);dialog.show();
    }
}
