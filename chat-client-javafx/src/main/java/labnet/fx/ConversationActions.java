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
    /** Creates a JSON request tagged with the operation name op. */
    private static ObjectNode req(String op) { return JsonCodec.object(op); }
    /** Adds the target username to a request for op. */
    private static ObjectNode user(String op,String name) { return req(op).put("username",name); }
    /** Reads key k from node n as text, defaulting to an empty string. */
    private static String text(JsonNode n,String k) { return n.path(k).asText(""); }
    /** Converts a nonblank protocol label s to sentence case for display. */
    private static String human(String s) { return s.isBlank()?"":s.substring(0,1).toUpperCase(Locale.ROOT)+s.substring(1).toLowerCase(Locale.ROOT); }
    /** Creates a button with the given name, action and matching visual style. */
    private static Button button(String name,Runnable action) {
        var b=new Button(name);
        String style=Set.of("Open chat","Search","Save profile","Accept","New group","New category","Add member","Unblock").contains(name)?"management-primary":
                Set.of("Decline","Remove","Block","Delete","Delete group","Clear profile data","Cancel request","Leave group","Transfer ownership").contains(name)?"management-danger":"management-secondary";
        b.getStyleClass().addAll("management-button",style); b.setMaxWidth(Double.MAX_VALUE); b.setOnAction(e->action.run()); return b;
    }
    /** Builds a wrapping label for value. */
    private static Label label(String value) { var l=new Label(value); l.setWrapText(true); return l; }
    private static final class View {
        final AccountContext account; final Dialog<Void> dialog=new Dialog<>(); final VBox body=new VBox(12); final Label status=label("");
        boolean busy;
        // Retained for this management view only; never silently retry a mutation with a new UUID.
        ObjectNode pendingGroupCreate;
        /** Creates a management dialog for account a with the supplied owner, title and subtitle. */
        View(AccountContext a,Window owner,String title,String subtitle) {
            account=a; dialog.setTitle(title+" | Leafgram"); dialog.initOwner(owner); dialog.setResizable(true);
            var pane=dialog.getDialogPane(); pane.getStyleClass().addAll("auth-dialog","management-dialog"); FontScale.style(pane);
            pane.setPrefWidth(650); body.setPadding(new Insets(0));
            var heading=label(title); heading.getStyleClass().add("auth-title"); var sub=label(subtitle+"  •  "+a.name()); sub.getStyleClass().add("auth-subtitle");
            status.getStyleClass().add("muted-label"); status.setMinHeight(28);
            var content=new VBox(12,heading,sub,body); content.setPadding(new Insets(20));
            var scroll=new ScrollPane(content); scroll.setFitToWidth(true); scroll.setPrefViewportHeight(570); scroll.setPrefViewportWidth(620); scroll.getStyleClass().add("management-scroll"); scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER);
            var container=new VBox(0,scroll,status);VBox.setVgrow(scroll,Priority.ALWAYS);status.setPadding(new Insets(6,20,8,20));
            pane.setContent(container); pane.getButtonTypes().add(ButtonType.CLOSE);
            styleDialogButtons(pane);
        }
        /** Sends request when online and idle, then passes the successful reply to done. */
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
        /** Runs a modifying request, refreshes the account's chat list and invokes done on success. */
        void mutate(ObjectNode request,Runnable done) { call(request,r->{account.refreshUsers();status.setText("Changes saved.");done.run();}); }
        /** Opens the private conversation for name using the server's chat ID. */
        void open(String name) { call(user("PRIVATE_OPEN",name),r->{account.openChat(r.path("chatId").asLong());dialog.close();}); }
        /** Shows the dialog and runs first when it becomes visible. */
        void show(Runnable first) { dialog.setOnShown(e->first.run());dialog.show(); }
        /** Returns the window that owns this view's child dialogs. */
        Window window(){return dialog.getDialogPane().getScene().getWindow();}
    }
    /** Creates a list whose cells use renderer to format JSON rows. */
    private static ListView<JsonNode> list(Function<JsonNode,String> renderer) {
        var list=new ListView<JsonNode>(); list.setPrefHeight(235); list.getStyleClass().add("management-list"); list.setPlaceholder(label("Nothing to show yet"));
        list.setCellFactory(v->new ListCell<>() {
            /** Renders node n or clears the text when the reused cell is empty. */
            @Override protected void updateItem(JsonNode n,boolean empty){super.updateItem(n,empty);setText(empty||n==null?null:renderer.apply(n));} });
        return list;
    }
    /** Populates list from the items array of reply. */
    private static void fill(ListView<JsonNode> list,JsonNode reply){var rows=new ArrayList<JsonNode>();reply.path("items").forEach(rows::add);var selected=list.getSelectionModel().getSelectedItem(); list.getItems().setAll(rows); if(selected!=null) for(var item:rows) if((selected.has("id")&&selected.path("id").equals(item.path("id")))||(selected.has("username")&&selected.path("username").equals(item.path("username")))) {list.getSelectionModel().select(item);break;}}
    /** Runs action on the selected list row or reports the missing selection in view v. */
    private static void selected(View v,ListView<JsonNode> list,Consumer<JsonNode> action){var n=list.getSelectionModel().getSelectedItem();if(n==null)v.status.setText("Select an item first.");else action.accept(n);}
    /** Groups the supplied buttons under a titled section heading. */
    private static VBox section(String title,Button... bs){
        var heading=label(title); heading.getStyleClass().add("management-section-title");
        var grid=new GridPane(); grid.setHgap(10); grid.setVgap(10);
        for(int i=0;i<2;i++){var col=new ColumnConstraints();col.setPercentWidth(50);col.setHgrow(Priority.ALWAYS);grid.getColumnConstraints().add(col);}
        for(int i=0;i<bs.length;i++){grid.add(bs[i],i%2,i/2);GridPane.setFillWidth(bs[i],true);}
        if(bs.length==1)GridPane.setColumnSpan(bs[0],2);
        var box=new VBox(10,heading,grid);box.getStyleClass().add("management-section");return box;
    }
    /** Applies management styles to the buttons in pane. */
    private static void styleDialogButtons(DialogPane pane){
        for(var type:pane.getButtonTypes()){
            var node=pane.lookupButton(type);
            if(node!=null)node.getStyleClass().addAll("management-button",type.getButtonData()==ButtonBar.ButtonData.OK_DONE?"management-primary":"management-secondary");
        }
    }
    /** Disables the supplied buttons until list l has a selected row. */
    private static void selectionRequired(ListView<JsonNode> l,Button... buttons){
        for(var button:buttons)button.disableProperty().bind(l.getSelectionModel().selectedItemProperty().isNull());
    }
    /** Creates a text field with the supplied prompt. */
    private static TextField field(String prompt){var t=new TextField();t.setPromptText(prompt);return t;}
    /** Prompts in view v with title and initial text and passes confirmed input to done. */
    private static void input(View v,String title,String initial,Consumer<String> done){
        var d=new Dialog<String>(); d.initOwner(v.window());d.setTitle(title);d.setResizable(true);var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");FontScale.style(p);
        var t=field(title);t.setText(initial);var form=new VBox(10,label(title),t);form.getStyleClass().add("management-form");p.setContent(form);p.setPrefWidth(430);var save=new ButtonType("Save",ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(save,ButtonType.CANCEL);styleDialogButtons(p);p.lookupButton(save).disableProperty().bind(t.textProperty().isEmpty());d.setResultConverter(b->b==save?t.getText().strip():null);d.showAndWait().ifPresent(done);
    }
    /** Shows a confirmation under owner with title, explanation and the requested action label. */
    static boolean confirm(Window owner,String title,String explanation,String action){
        var d=new Dialog<ButtonType>(); d.initOwner(owner);d.setTitle(title+" | Leafgram");
        var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");FontScale.style(p);
        var h=label(title);h.getStyleClass().add("auth-title");var content=new VBox(12,h,label(explanation));content.getStyleClass().add("management-form");p.setContent(content);p.setPrefWidth(440);
        var yes=new ButtonType(action,ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(ButtonType.CANCEL,yes);styleDialogButtons(p);
        p.lookupButton(yes).getStyleClass().remove("management-primary");p.lookupButton(yes).getStyleClass().add("management-danger");
        ((Button)p.lookupButton(yes)).setDefaultButton(false);((Button)p.lookupButton(ButtonType.CANCEL)).setDefaultButton(true);
        return d.showAndWait().filter(b->b==yes).isPresent();
    }
    /** Displays options in view v using title and render, then passes the selected item to done. */
    private static void choose(View v,String title,List<JsonNode> options,Function<JsonNode,String> render,Consumer<JsonNode> done){
        if(options.isEmpty()){v.status.setText("No eligible items.");return;}
        var d=new Dialog<JsonNode>();d.initOwner(v.window());d.setTitle(title);d.setResizable(true);var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");FontScale.style(p);
        var l=list(render);l.getItems().setAll(options);p.setContent(l);p.setPrefWidth(450);var ok=new ButtonType("Select",ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(ok,ButtonType.CANCEL);styleDialogButtons(p);p.lookupButton(ok).disableProperty().bind(l.getSelectionModel().selectedItemProperty().isNull());d.setResultConverter(b->b==ok?l.getSelectionModel().getSelectedItem():null);d.showAndWait().ifPresent(done);
    }
    /** Collects the items array from reply r into a list. */
    private static List<JsonNode> items(JsonNode r){var a=new ArrayList<JsonNode>();r.path("items").forEach(a::add);return a;}
    /** Opens username search and contact actions for account a under owner. */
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
        selectionRequired(l,view);
        request.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!n.path("can_request").asBoolean();},l.getSelectionModel().selectedItemProperty()));
        l.setOnMouseClicked(e->{if(e.getClickCount()==2&&!open.isDisabled())open.fire();});
        var hint=label("Private chats require mutually accepted contacts.");hint.getStyleClass().add("auth-hint");
        v.body.getChildren().addAll(bar,l,hint,section("Conversation",open,view),section("Connect",request));v.show(q::requestFocus);
    }
    /** Shows contacts and pending contact actions for account a under owner. */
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
        selectionRequired(l,view,remove,block);
        open.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!text(n,"status").equals("ACCEPTED");},l.getSelectionModel().selectedItemProperty()));
        var incoming=Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n!=null&&text(n,"status").equals("PENDING")&&!n.path("outgoing").asBoolean();},l.getSelectionModel().selectedItemProperty());
        accept.disableProperty().bind(incoming.not());decline.disableProperty().bind(incoming.not());
        move.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!text(n,"status").equals("ACCEPTED");},l.getSelectionModel().selectedItemProperty()));
        var requests=section("Incoming request",accept,decline);requests.visibleProperty().bind(incoming);requests.managedProperty().bind(incoming);
        var outgoing=Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n!=null&&text(n,"status").equals("PENDING")&&n.path("outgoing").asBoolean();},l.getSelectionModel().selectedItemProperty());
        var sent=section("Outgoing request",cancel);sent.visibleProperty().bind(outgoing);sent.managedProperty().bind(outgoing);
        v.body.getChildren().addAll(l,section("Conversation",open,view),requests,sent,section("Manage selected contact",move,remove,block),section("Contact tools",button("Find people",()->find(a,v.window())),button("Categories",()->categories(a,v.window())),button("Blocked users",()->blocked(a,v.window())),button("Refresh",refresh)));
        l.setOnMouseClicked(e->{if(e.getClickCount()==2&&!open.isDisabled())open.fire();});v.show(refresh);
    }
    /** Moves contact to category id through view v and refreshes the list on success. */
    private static void moveCategory(View v,JsonNode contact,long id,Runnable refresh){
        var request=user("CATEGORY_MOVE",text(contact,"username"));if(id==0)request.putNull("categoryId");else request.put("categoryId",id);v.mutate(request,refresh);
    }
    /** Opens the blocked-user list for account a under owner. */
    private static void blocked(AccountContext a,Window owner){var v=new View(a,owner,"Blocked users","Manage blocked contacts.");var l=list(n->text(n,"username"));Runnable refresh=()->v.call(req("BLOCKS"),r->fill(l,r));v.body.getChildren().addAll(l,section("Blocked contact",button("Unblock",()->selected(v,l,n->v.mutate(user("UNBLOCK",text(n,"username")),refresh))),button("Refresh",refresh)));v.show(refresh);}
    /** Opens category management for account a under owner. */
    private static void categories(AccountContext a,Window owner){var v=new View(a,owner,"Contact categories","Organize your contact list.");var l=list(n->text(n,"name"));Runnable refresh=()->v.call(req("CATEGORIES"),r->fill(l,r));v.body.getChildren().addAll(l,section("Category actions",button("New category",()->input(v,"Category name","",n->v.mutate(req("CATEGORY_CREATE").put("name",n),refresh))),button("Rename",()->selected(v,l,n->input(v,"Category name",text(n,"name"),name->v.mutate(req("CATEGORY_RENAME").put("categoryId",n.path("id").asLong()).put("name",name),refresh)))),button("Delete",()->selected(v,l,n->{if(confirm(v.window(),"Delete category?","Contacts in this category will become uncategorized. Contacts and messages remain.","Delete"))v.mutate(req("CATEGORY_DELETE").put("categoryId",n.path("id").asLong()),refresh);}))));v.show(refresh);}
    /** Shows group creation and management for account a under owner. */
    static void groups(AccountContext a,Window owner){
        var v=new View(a,owner,"Groups","Create a group or select an existing one.");var l=list(n->text(n,"title")+"   ·   "+human(text(n,"role")));
        Runnable refresh=()->v.call(req("CHAT_LIST"),r->{l.getItems().setAll(items(r).stream().filter(n->text(n,"type").equals("GROUP")&&!n.path("is_system").asBoolean()).toList());});
        var remove=button("Delete group",()->selected(v,l,n->{if(confirm(v.window(),"Delete group?","This permanently deletes the group and its message history for all members.","Delete group"))v.mutate(req("GROUP_DELETE").put("chatId",n.path("id").asLong()),refresh);}));
        remove.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||!text(n,"role").equals("OWNER");},l.getSelectionModel().selectedItemProperty()));
        var open=button("Open chat",()->selected(v,l,n->{a.openChat(n.path("id").asLong());v.dialog.close();}));
        var membersButton=button("Members and roles",()->selected(v,l,n->members(a,v.window(),n)));
        var photo=button("Group photo",()->selected(v,l,n->ChatPhotoDialog.show(a,v.window(),null,n.path("id").asLong(),!text(n,"role").equals("MEMBER"))));
        var edit=button("Edit group",()->selected(v,l,n->groupForm(v,n,refresh)));
        var leave=button("Leave group",()->selected(v,l,n->{if(confirm(v.window(),"Leave group?","You will lose access to this group.","Leave group"))v.mutate(req("GROUP_LEAVE").put("chatId",n.path("id").asLong()),refresh);}));
        selectionRequired(l,open,membersButton,photo,leave);
        edit.disableProperty().bind(Bindings.createBooleanBinding(()->{var n=l.getSelectionModel().getSelectedItem();return n==null||text(n,"role").equals("MEMBER");},l.getSelectionModel().selectedItemProperty()));
        v.body.getChildren().addAll(l,section("Conversations",button("New group / retry",()->groupForm(v,null,refresh)),open,button("Forget pending creation",()->{
            if(v.pendingGroupCreate!=null&&confirm(v.window(),"Forget pending creation?","The server may already have created this group. Refresh the list before starting a new creation.","Forget")){v.pendingGroupCreate=null;refresh.run();}
        })),section("Manage group",membersButton,photo,edit,leave,button("Refresh",refresh)),section("Owner actions",remove));v.show(refresh);
    }
    /** Keeps the group creation request in view v until its outcome is known. */
    private static void sendGroupCreate(View v,ObjectNode request){
        v.pendingGroupCreate=request;
        v.call(request,r->{v.pendingGroupCreate=null;v.account.refreshUsers();v.account.openChat(r.path("chatId").asLong());v.dialog.close();});
    }
    /** Creates or edits group in view v and invokes refresh after a successful change. */
    private static void groupForm(View v,JsonNode group,Runnable refresh){
        if(group==null&&v.pendingGroupCreate!=null){
            if(confirm(v.window(),"Retry group creation?","Retry the previous group creation with its original operation ID. This cannot create a duplicate if the server already accepted it.","Retry"))sendGroupCreate(v,v.pendingGroupCreate);
            return;
        }
        var d=new Dialog<ObjectNode>();d.initOwner(v.window());d.setTitle(group==null?"New group":"Edit group");d.setResizable(true);var p=d.getDialogPane();p.getStyleClass().addAll("auth-dialog","management-dialog");FontScale.style(p);
        var name=field("Group name");var desc=new TextArea();desc.setPromptText("Description (optional)");desc.setPrefRowCount(3);if(group!=null){name.setText(text(group,"title"));desc.setText(text(group,"description"));}var form=new VBox(10,label("Group name"),name,label("Description"),desc);form.getStyleClass().add("management-form");p.setContent(form);p.setPrefWidth(460);var save=new ButtonType("Save",ButtonBar.ButtonData.OK_DONE);p.getButtonTypes().addAll(save,ButtonType.CANCEL);styleDialogButtons(p);p.lookupButton(save).disableProperty().bind(name.textProperty().isEmpty());
        d.setResultConverter(b->{if(b!=save)return null;var n=req(group==null?"GROUP_CREATE":"GROUP_EDIT").put("title",name.getText().strip());if(!desc.getText().isBlank())n.put("description",desc.getText().strip());if(group!=null)n.put("chatId",group.path("id").asLong());else n.put("operationId",UUID.randomUUID().toString());return n;});d.showAndWait().ifPresent(n->{if(group==null)sendGroupCreate(v,n);else v.call(n,r->{v.account.refreshUsers();refresh.run();});});
    }
    /** Shows membership and role actions for group using account a and the owner window. */
    private static void members(AccountContext a,Window owner,JsonNode group){
        long id=group.path("id").asLong(); var v=new View(a,owner,"Group members",text(group,"title"));
        var l=list(n->text(n,"username")+"   ·   "+human(text(n,"role")));
        Runnable refresh=()->v.call(req("GROUP_MEMBERS").put("chatId",id),r->fill(l,r));
        Supplier<String> myRole=()->l.getItems().stream().filter(n->a.name().equals(text(n,"username"))).map(n->text(n,"role")).findFirst().orElse("");
        var add=button("Add member",()->v.call(req("CONTACTS"),r->choose(v,"Choose contact",items(r).stream().filter(n->text(n,"status").equals("ACCEPTED")&&l.getItems().stream().noneMatch(m->text(m,"username").equals(text(n,"username")))).toList(),n->text(n,"username"),n->v.mutate(user("GROUP_ADD",text(n,"username")).put("chatId",id),refresh))));
        var remove=button("Remove",()->selected(v,l,n->{if(confirm(v.window(),"Remove member?","The selected member will lose access to the group.","Remove"))v.mutate(user("GROUP_REMOVE",text(n,"username")).put("chatId",id),refresh);}));
        var ownerButton=button("Make owner",()->selected(v,l,n->v.mutate(user("GROUP_ROLE",text(n,"username")).put("chatId",id).put("role","OWNER"),refresh)));
        var adminButton=button("Make admin",()->selected(v,l,n->v.mutate(user("GROUP_ROLE",text(n,"username")).put("chatId",id).put("role","ADMIN"),refresh)));
        var memberButton=button("Make member",()->selected(v,l,n->v.mutate(user("GROUP_ROLE",text(n,"username")).put("chatId",id).put("role","MEMBER"),refresh)));
        var transfer=button("Transfer ownership",()->selected(v,l,n->{if(confirm(v.window(),"Transfer ownership?","You will become a member. The selected user becomes an owner.","Transfer ownership"))v.mutate(user("GROUP_TRANSFER",text(n,"username")).put("chatId",id),refresh);}));
        var selected=l.getSelectionModel().selectedItemProperty();
        add.disableProperty().bind(Bindings.createBooleanBinding(()->!Set.of("OWNER","ADMIN").contains(myRole.get()),l.getItems()));
        remove.disableProperty().bind(Bindings.createBooleanBinding(()->{
            var n=selected.get(); if(n==null)return true;
            String role=text(n,"role"), me=myRole.get();
            if(a.name().equals(text(n,"username")))return true; // use Leave group for yourself
            if(role.equals("OWNER")&&l.getItems().stream().filter(m->text(m,"role").equals("OWNER")).count()<=1)return true;
            return !me.equals("OWNER")&&!(me.equals("ADMIN")&&role.equals("MEMBER"));
        },selected,l.getItems()));
        for(var pair:Map.of(ownerButton,"OWNER",adminButton,"ADMIN",memberButton,"MEMBER").entrySet()){
            String wanted=pair.getValue();
            pair.getKey().disableProperty().bind(Bindings.createBooleanBinding(()->{
                var n=selected.get();if(n==null||!myRole.get().equals("OWNER")||text(n,"role").equals(wanted))return true;
                return text(n,"role").equals("OWNER")&&l.getItems().stream().filter(m->text(m,"role").equals("OWNER")).count()<=1;
            },selected,l.getItems()));
        }
        transfer.disableProperty().bind(Bindings.createBooleanBinding(()->selected.get()==null||!myRole.get().equals("OWNER")||a.name().equals(text(selected.get(),"username")),selected,l.getItems()));
        v.body.getChildren().addAll(l,section("Membership",add,remove),section("Roles and ownership",ownerButton,adminButton,memberButton,transfer,button("Refresh",refresh)));v.show(refresh);
    }
    /** Pairs a profile field title with its displayed value. */
    private static VBox profileValue(String title,String value){
        var key=label(title);key.getStyleClass().add("auth-hint");var data=label(value.isBlank()?"Not provided":value);data.getStyleClass().add("profile-value");return new VBox(4,key,data);
    }
    /** Shows username's profile under owner using account a and enables changes in edit mode. */
    static void profile(AccountContext a,Window owner,String username,boolean edit){
        var v=new View(a,owner,edit?"My profile":username,edit?"Edit personal details and privacy":"Profile information");
        if(!edit){
            v.show(()->v.call(user("PROFILE_SUMMARY",username),r->{
                v.body.getChildren().clear();
                if(r.path("can_view").asBoolean()){
                    var n=r.path("profile");var h=label("Personal information");h.getStyleClass().add("management-section-title");
                    var info=new VBox(12,h,profileValue("Name",(text(n,"first_name")+" "+text(n,"last_name")).strip()),profileValue("Email",text(n,"email")),profileValue("Birth date",text(n,"birth_date")),profileValue("About me",text(n,"about")));info.getStyleClass().add("management-section");v.body.getChildren().addAll(info,button("View profile photo",()->ChatPhotoDialog.show(a,v.window(),username,0,false)));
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
        String[][] settings={{"EVERYONE","Everyone","Anyone can see your details. Only accepted contacts can start a chat."},{"CONTACTS","Contacts only","Accepted contacts can see your details and start a chat."},{"NOBODY","Only me","Nobody else can see your details. Accepted contacts can still message you."}};
        for(var setting:settings){var radio=new RadioButton(setting[1]);radio.setUserData(setting[0]);radio.setToggleGroup(visibility);radio.getStyleClass().add("privacy-radio");options.put(setting[0],radio);var hint=label(setting[2]);hint.getStyleClass().add("auth-hint");var option=new VBox(4,radio,hint);option.getStyleClass().add("privacy-option");option.setOnMouseClicked(e->radio.setSelected(true));privacy.getChildren().add(option);}
        privacy.getChildren().add(label("Private messaging requires accepted contacts. Blocking always prevents private messaging."));
        privacy.getChildren().add(button("Invitation privacy",()->invitationPrivacy(a,v.window())));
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
        v.body.getChildren().addAll(info,privacy,section("Profile photo",button("View / change photo",()->ChatPhotoDialog.show(a,v.window(),a.name(),0,true))),section("Personal data",clear));
        // Disable saving during network requests, including initial load and failed saves.
        v.body.disableProperty().addListener((o,old,disabled)->save.setDisable(disabled||visibility.getSelectedToggle()==null));
        v.show(()->v.call(req("PROFILE_GET"),r->{var n=r.path("items").path(0);if(n.isMissingNode()){v.status.setText("Profile unavailable.");return;}read.accept(n);save.setDisable(visibility.getSelectedToggle()==null);}));
    }
    /** Opens group and call invitation preferences for account a under owner. */
    private static void invitationPrivacy(AccountContext a,Window owner){
        var v=new View(a,owner,"Invitation privacy","These controls apply on the server to new invitations, not to calls you already joined.");
        var calls=new CheckBox("Allow incoming audio/video call invitations");var groups=new CheckBox("Allow other users to add me to groups");
        var save=button("Save privacy",()->v.call(req("PRIVACY_SET").put("allowCalls",calls.isSelected()).put("allowGroupAdd",groups.isSelected()),r->v.status.setText("Invitation privacy saved")));
        v.body.getChildren().addAll(calls,groups,save);v.show(()->v.call(req("PRIVACY_GET"),r->{calls.setSelected(r.path("allowCalls").asBoolean());groups.setSelected(r.path("allowGroupAdd").asBoolean());}));
    }
    /** Adds the chat menu style to menu only once. */
    static void styleMenu(ContextMenu menu) {
        if (!menu.getStyleClass().contains("pms-menu")) menu.getStyleClass().add("pms-menu");
        FontScale.style(menu.getScene());   // Step 10: with the font size of the shown account
    }
    /** Configures the messaging dialog's pane, optional owner, title and width. */
    private static DialogPane messagingPane(Dialog<?> dialog, Window owner, String title, double width) {
        if (owner != null) dialog.initOwner(owner);
        dialog.setTitle(title + " | Leafgram"); dialog.setResizable(true);
        var pane = dialog.getDialogPane();
        pane.getStyleClass().addAll("auth-dialog", "management-dialog", "messaging-dialog");
        FontScale.style(pane);
        pane.setPrefWidth(width); return pane;
    }
    /** Builds the title and subtitle area shared by messaging dialogs. */
    private static VBox messagingBody(String title, String subtitle) {
        var heading = label(title); heading.getStyleClass().add("auth-title");
        var sub = label(subtitle); sub.getStyleClass().add("auth-subtitle");
        var body = new VBox(10, heading, sub); body.getStyleClass().add("messaging-body"); return body;
    }
    /** Presents rendered options under owner with title, subtitle and action label, returning the optional
     * selection. */
    static <T> Optional<T> selectOption(Window owner, String title, String subtitle, String action, List<T> options, Function<T,String> render) {
        if (options.isEmpty()) return Optional.empty();
        boolean retry = "Retry sending".equals(title);
        var dialog = new Dialog<T>(); var pane = messagingPane(dialog, owner, title, retry?650:460);
        var body = messagingBody(title, subtitle);
        var choices = new ListView<T>(); choices.getStyleClass().add("management-list");
        choices.setPrefHeight(retry ? Math.min(390,Math.max(165,options.size()*140+20)) : Math.min(250, Math.max(66, options.size()*44+12)));
        if (retry) { choices.setMinHeight(160); VBox.setVgrow(choices,Priority.ALWAYS); }
        choices.getItems().setAll(options);
        choices.setCellFactory(v -> new ListCell<>() {
            /** Renders the option item and clears reused cell content when empty. */
            @Override protected void updateItem(T item, boolean empty) {
                super.updateItem(item, empty); setText(null); setGraphic(null);
                if (!empty && item != null) {
                    var value = label(render.apply(item));
                    value.prefWidthProperty().bind(Bindings.max(120,choices.widthProperty().subtract(62)));
                    value.setMinHeight(Region.USE_PREF_SIZE);
                    if(retry) value.getStyleClass().add("retry-entry");
                    setGraphic(value);
                }
            }
        });
        choices.getSelectionModel().selectFirst(); body.getChildren().add(choices); pane.setContent(body);
        var ok = new ButtonType(action, ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(ButtonType.CANCEL, ok); styleDialogButtons(pane);
        pane.lookupButton(ok).disableProperty().bind(choices.getSelectionModel().selectedItemProperty().isNull());
        dialog.setResultConverter(type -> type == ok ? choices.getSelectionModel().getSelectedItem() : null);
        return dialog.showAndWait();
    }
    /** Opens the message editor under owner with the original text. */
    static Optional<String> edit(Window owner,String original) {
        var dialog = new Dialog<String>();
        var pane = messagingPane(dialog,owner,"Edit message",580);
        var body = messagingBody("Edit message","Enter starts a new line. Ctrl+Enter saves the changes.");
        var input = new TextArea(original);
        input.getStyleClass().add("leaf-editor");
        input.setAccessibleText("Message text");
        input.setWrapText(true);
        input.setPrefRowCount(7);
        VBox.setVgrow(input,Priority.ALWAYS);
        var count = label("");
        var save = new ButtonType("Save changes", ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().setAll(ButtonType.CANCEL,save);
        styleDialogButtons(pane);
        var button=(Button)pane.lookupButton(save);
        Runnable check=()->{
            int bytes=labnet.Frame.bytes(input.getText()).length;
            count.setText(bytes+" / 4096 bytes");
            count.getStyleClass().setAll("label", bytes>4096?"auth-error":"auth-hint");
            button.setDisable(input.getText().isBlank() || original.equals(input.getText()) || bytes>4096);
        };
        input.textProperty().addListener((v,old,value)->check.run());
        check.run();
        input.addEventFilter(javafx.scene.input.KeyEvent.KEY_PRESSED,e->{
            if(e.isShortcutDown() && e.getCode()==javafx.scene.input.KeyCode.ENTER) {e.consume();button.fire();}
        });
        body.getChildren().addAll(input,count);
        pane.setContent(body);
        dialog.setResultConverter(b->b==save?input.getText():null);
        dialog.setOnShown(e->{input.requestFocus();input.end();});
        return dialog.showAndWait();
    }

    /** Opens a reaction chooser under owner for the requested action. */
    static Optional<String> reaction(Window owner,String action) {
        var dialog=new Dialog<String>();
        var pane=messagingPane(dialog,owner,action,410);
        var body=messagingBody(action,"Choose a reaction");
        var keys=new FlowPane(8,8);
        for(String emoji:EmojiPalette.REACTIONS) keys.getChildren().add(EmojiPalette.key(emoji,v->{
            dialog.setResult(v);
            dialog.close();
        }));
        body.getChildren().add(keys);
        pane.setContent(body);
        pane.getButtonTypes().add(ButtonType.CANCEL);
        dialog.setResultConverter(b->null);
        styleDialogButtons(pane);
        return dialog.showAndWait();
    }

    /** Shows message state information for account in a dialog attached to owner. */
    static void states(Window owner, AccountContext account) {
        var d=new Dialog<Void>();
        var pane=messagingPane(d,owner,"Message states",580);
        var body=messagingBody("Message states","Fast transitions may only appear briefly. Unconfirmed means the server outcome is unknown.");
        if (account!=null && account.online()) {
            var trace=label("");
            trace.getStyleClass().add("last-send");
            trace.textProperty().bind(Bindings.concat("Latest send  ·  ",account.lastSendProperty()));
            trace.managedProperty().bind(trace.visibleProperty());
            trace.visibleProperty().bind(account.lastSendProperty().isNotEmpty());
            body.getChildren().add(trace);
        }
        String[][] states={
            {"Created","Prepared on this device."},{"Queued","Saved locally, waiting to send."},
            {"Sending","Waiting for server confirmation."},{"Accepted","Stored by the server."},
            {"Pending delivery","No recipient has acknowledged delivery."},
            {"Partially delivered","Some recipients have received it."},
            {"Delivered","All recipients have received it."},
            {"Partially read","Some recipients have read it."},
            {"Read","All recipients have read it."},{"Failed","Saving failed or the server rejected the request."}};
        var grid=new GridPane();
        grid.setHgap(15);grid.setVgap(10);
        var left=new ColumnConstraints();left.setPercentWidth(38);
        var right=new ColumnConstraints();right.setPercentWidth(62);
        grid.getColumnConstraints().addAll(left,right);
        for(int i=0;i<states.length;i++){
            var state=label(states[i][0]);
            state.getStyleClass().add(i==9?"auth-error":"auth-field-label");
            grid.addRow(i,state,label(states[i][1]));
        }
        var scroller=new ScrollPane(grid);scroller.getStyleClass().add("states-scroll");scroller.setFitToWidth(true);scroller.setPrefViewportHeight(350);
        body.getChildren().add(scroller);
        pane.setContent(body);
        pane.getButtonTypes().add(ButtonType.CLOSE);
        styleDialogButtons(pane);
        d.show();
    }

    /** Shows rendered options under owner with title, subtitle and action label. Each selected destination gets
     * its own reliable send. */
    static <T> Optional<List<T>> selectOptions(Window owner, String title, String subtitle, String action, List<T> options, Function<T,String> render) {
        if (options.isEmpty()) return Optional.empty();
        var dialog = new Dialog<List<T>>(); var pane = messagingPane(dialog, owner, title, 460);
        var body = messagingBody(title, subtitle);
        var choices = new VBox(8); var selected = new LinkedHashSet<T>();
        var count = new javafx.beans.property.SimpleIntegerProperty(0);
        for (T option : options) {
            var check = new CheckBox(render.apply(option)); check.setWrapText(true);
            check.selectedProperty().addListener((o, before, now) -> {
                if(now) selected.add(option); else selected.remove(option); count.set(selected.size());
            });
            choices.getChildren().add(check);
        }
        var scroll = new ScrollPane(choices); scroll.setFitToWidth(true); scroll.setPrefViewportHeight(250);
        var summary = label(""); summary.textProperty().bind(count.asString("Selected: %d"));
        body.getChildren().addAll(scroll, summary); pane.setContent(body);
        var ok = new ButtonType(action, ButtonBar.ButtonData.OK_DONE);
        pane.getButtonTypes().addAll(ButtonType.CANCEL, ok); styleDialogButtons(pane);
        pane.lookupButton(ok).disableProperty().bind(count.isEqualTo(0));
        dialog.setResultConverter(type -> type == ok ? List.copyOf(selected) : null);
        return dialog.showAndWait();
    }
    /** Rebuilds target with the forwarded marker and quoted references from line. */
    static void renderReferences(VBox target, labnet.fx.model.ChatLine line) {
        target.getChildren().clear();
        if (line.forwarded()) { var tag = label("Forwarded message"); tag.getStyleClass().add("forward-label"); target.getChildren().add(tag); }
        for (String excerpt : line.quotes()) {
            var title = label("Quoted message"); title.getStyleClass().add("reference-title");
            var text = label(excerpt); text.getStyleClass().add("reference-text");
            var block = new VBox(3, title, text); block.getStyleClass().add("quote-card"); target.getChildren().add(block);
        }
        target.setVisible(!target.getChildren().isEmpty()); target.setManaged(target.isVisible());
    }
    /** Creates a titled section for the message details dialog. */
    private static VBox detailSection(String title) {
        var heading = label(title); heading.getStyleClass().add("management-section-title");
        var section = new VBox(8, heading); section.getStyleClass().add("management-section"); return section;
    }
    /** Sets the chooser's initial safe filename and derives a filter from its extension. */
    static void configureSaveChooser(javafx.stage.FileChooser chooser, String safeName) {
        chooser.setInitialFileName(safeName);
        int dot = safeName.lastIndexOf('.');
        if (dot > 0) {
            String extension = safeName.substring(dot+1);
            if (extension.matches("[A-Za-z0-9]{1,12}")) chooser.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter(extension.toUpperCase(java.util.Locale.ROOT)+" file", "*."+extension));
        }
        chooser.getExtensionFilters().add(new javafx.stage.FileChooser.ExtensionFilter("All files", "*.*"));
    }
    /** Formats a receipt timestamp for display, handling an unparseable value gracefully. */
    private static String receiptTime(String value) {
        try { return java.time.OffsetDateTime.parse(value.replace(' ', 'T')).atZoneSameInstant(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss")); }
        catch (java.time.DateTimeException invalid) { return value; }
    }
    /** Builds a delivery and read status row from receipt node n. */
    private static HBox receiptRow(JsonNode n) {
        String read = text(n,"read_at"), delivered = text(n,"delivered_at");
        String state = !read.isBlank() ? "Read" : !delivered.isBlank() ? "Delivered" : "Pending delivery";
        var name = label(text(n,"username")); name.getStyleClass().add("detail-person");
        var spacer = new Region(); HBox.setHgrow(spacer,Priority.ALWAYS);
        var badge = label(state); badge.getStyleClass().addAll("receipt-pill", !read.isBlank()?"pill-read":!delivered.isBlank()?"pill-delivered":"pill-waiting");
        var row = new HBox(10,name,spacer,badge); row.setAlignment(Pos.CENTER_LEFT); row.getStyleClass().add("detail-row");
        var dates = label((delivered.isBlank()?"":"Delivered: "+receiptTime(delivered))+(read.isBlank()?"":"\nRead: "+receiptTime(read)));
        dates.getStyleClass().add("auth-hint"); dates.setVisible(!delivered.isBlank()||!read.isBlank()); dates.setManaged(dates.isVisible());
        var box=new VBox(3,row,dates); var container=new HBox(box); HBox.setHgrow(box,Priority.ALWAYS); return container;
    }
    /** Requests message details through account a and displays them in the focused window. */
    static void show(AccountContext a,ObjectNode request) {
        var owner=Window.getWindows().stream().filter(Window::isFocused).findFirst().orElse(null);
        if(owner==null)return;
        var dialog = new Dialog<Void>(); var pane = messagingPane(dialog,owner,"Message details",490);
        var body = messagingBody("Message details",a.title(a.current())+"  •  "+a.name());
        var content = new VBox(10); var loading = label("Loading message details..."); content.getChildren().add(loading);
        var scroll = new ScrollPane(content); scroll.setFitToWidth(true); scroll.setHbarPolicy(ScrollPane.ScrollBarPolicy.NEVER); scroll.getStyleClass().add("messaging-scroll");
        scroll.setPrefViewportHeight(112); body.getChildren().add(scroll); VBox.setVgrow(scroll,Priority.ALWAYS);
        pane.setContent(body); pane.getButtonTypes().add(ButtonType.CLOSE); styleDialogButtons(pane);
        dialog.setOnShown(e -> a.operation(request).whenComplete((r,error) -> {
            if(!dialog.isShowing())return;
            content.getChildren().clear();
            if(error!=null){content.getChildren().add(label(UiText.describe(error)));return;}
            var delivery=detailSection("Delivery and read status");
            for(var n:r.path("receipts"))delivery.getChildren().add(receiptRow(n));
            if(delivery.getChildren().size()==1)delivery.getChildren().add(label("No recipient receipts available."));
            content.getChildren().add(delivery);
            if(r.path("quotes").size()>0){var section=detailSection("Quoted messages");for(var n:r.path("quotes")){var q=label(text(n,"quoted_excerpt"));q.getStyleClass().add("quote-card");section.getChildren().add(q);}content.getChildren().add(section);}
            if(r.path("mentions").size()>0){var section=detailSection("Mentions");for(var n:r.path("mentions")){var tag=label("@"+text(n,"username"));tag.getStyleClass().add("forward-label");section.getChildren().add(tag);}content.getChildren().add(section);}
            if(r.path("forwarded").asBoolean()){var section=detailSection("Forwarded message");section.getChildren().add(label("This message was forwarded from another message."));content.getChildren().add(section);}
            content.applyCss(); content.layout(); scroll.setPrefViewportHeight(Math.max(100,Math.min(390,content.prefHeight(420)+12)));
            pane.getScene().getWindow().sizeToScene();
        })); dialog.show();
    }
    /** Opens account history under owner using the supplied cells, focuses focusId and invokes onClose when
     * dismissed. */
    static void history(AccountContext account, Window owner,
                        java.util.function.Supplier<ListCell<labnet.fx.model.ChatLine>> cells,
                        long focusId, Runnable onClose) {
        long chat=account.chatId(account.current()); if(chat==0)return;
        var dialog=new Dialog<Void>(); var pane=messagingPane(dialog,owner,"Conversation history",760);
        var body=messagingBody("Conversation history",account.title(account.current())+"  •  "+account.name());
        var history=new ListView<labnet.fx.model.ChatLine>(); history.setPrefHeight(Math.clamp(javafx.stage.Screen.getPrimary().getVisualBounds().getHeight()-505,170,380)); history.getStyleClass().addAll("management-list","history-list"); history.setPlaceholder(label("No messages on this page"));
        history.setCellFactory(v -> {
            var cell=cells.get();
            return cell;
        });
        javafx.beans.value.ChangeListener<labnet.client.ChatService.State> watch=(v,old,state)->{
            if (!account.online()) dialog.close();
        };
        account.stateProperty().addListener(watch);
        dialog.setOnHidden(e -> {
            account.stateProperty().removeListener(watch);
            onClose.run();
        });
        var older=button("Older messages",()->{});var newest=button("Newest messages",()->{});
        var summary=label("Loading history...");summary.getStyleClass().add("muted-label");
        var controls=new HBox(8,older,newest); controls.setAlignment(Pos.CENTER_LEFT);
        var author=field("Exact username (optional)");var contains=field("Text contains (optional)");
        var from=new DatePicker();from.setEditable(false);from.setPromptText("From (UTC)");
        var to=new DatePicker();to.setEditable(false);to.setPromptText("Through (UTC)");
        var search=button("Search",()->{});var clear=button("Clear filters",()->{});
        var filters=new VBox(6,new HBox(8,author,contains),new HBox(8,from,to),new HBox(8,search,clear));
        HBox.setHgrow(author,Priority.ALWAYS);HBox.setHgrow(contains,Priority.ALWAYS);
        body.getChildren().addAll(filters,controls,summary,history);VBox.setVgrow(history,Priority.ALWAYS);pane.setContent(body);
        pane.getButtonTypes().add(ButtonType.CLOSE);styleDialogButtons(pane);
        var cursor=new long[]{focusId>0 ? focusId+1 : Long.MAX_VALUE};var pageNumber=new int[]{1};
        var filter=new ObjectNode[]{JsonCodec.object("CHAT_HISTORY")};
        Runnable load=()->{
            older.setDisable(true);newest.setDisable(true);filters.setDisable(true);summary.setText("Loading history...");
            var request=filter[0].deepCopy().put("chatId",chat).put("limit",20);
            if(cursor[0]!=Long.MAX_VALUE)request.put("beforeMessageId",cursor[0]);
            account.operation(request).whenComplete((page,failed)->{
                if(!dialog.isShowing())return;newest.setDisable(false);filters.setDisable(false);
                if(failed!=null){summary.setText(UiText.describe(failed));return;}
                var lines=new ArrayList<labnet.fx.model.ChatLine>();long first=Long.MAX_VALUE;
                try{
                    for(var item:page.path("messages")){
                        var message=JsonCodec.read(item,labnet.protocol.ChatMessage.class);
                        first=Math.min(first,message.messageId());lines.add(labnet.fx.model.ChatLine.stored(message,account.name()));
                        if("CHAT_HISTORY".equals(request.path("type").asText()))account.viewedHistory(message);
                    }
                    history.getItems().setAll(lines);
                    if(!lines.isEmpty()) history.scrollTo(lines.size()-1);
                    if (focusId>0 && request.path("beforeMessageId").asLong()==focusId+1) {
                        var pin = lines.stream().filter(l -> l.messageId()==focusId).findFirst();
                        if (pin.isPresent()) history.getSelectionModel().select(pin.get());
                        else { summary.setText("The pinned message is no longer available."); return; }
                    }
                    boolean more=first!=Long.MAX_VALUE&&page.path("hasMore").asBoolean();cursor[0]=first;older.setDisable(!more);
                    boolean searching="CHAT_SEARCH".equals(request.path("type").asText());
                    summary.setText((searching?"Matches · page ":"Page ")+pageNumber[0]+"  •  "+lines.size()+" messages"+(more?"  •  Older results available":"  •  No more results"));
                }catch(java.io.IOException invalid){summary.setText("Invalid history response");}
            });
        };
        Runnable restart=()->{cursor[0]=Long.MAX_VALUE;pageNumber[0]=1;load.run();};
        search.setOnAction(e->{
            var q=JsonCodec.object("CHAT_SEARCH");String user=author.getText().strip(),term=contains.getText().strip();
            if(!user.isEmpty()){if(!labnet.Frame.validName(user)){summary.setText("Enter a valid exact username.");return;}q.put("author",user);}
            if(!term.isEmpty()){if(term.length()>256){summary.setText("Search text is limited to 256 characters.");return;}q.put("content",term);}
            if(from.getValue()!=null)q.put("dateFrom",from.getValue().toString());if(to.getValue()!=null)q.put("dateTo",to.getValue().toString());
            if(from.getValue()!=null&&to.getValue()!=null&&from.getValue().isAfter(to.getValue())){summary.setText("From must not be after Through.");return;}
            if(q.size()==1){summary.setText("Enter at least one search filter.");return;}filter[0]=q;restart.run();
        });
        clear.setOnAction(e->{author.clear();contains.clear();from.setValue(null);to.setValue(null);filter[0]=JsonCodec.object("CHAT_HISTORY");restart.run();});
        older.setOnAction(e->{pageNumber[0]++;load.run();});newest.setOnAction(e->restart.run());
        dialog.setOnShown(e->load.run());dialog.show();
    }
    /** Translates failure into a short user-facing error dialog. */
    static void error(Throwable failure) { error("Unable to continue", UiText.describe(failure)); }
    /** A refused action, in the same dialog as the errors: {@code heading} says what happened, {@code text} why. */
    static void error(String heading, String text) {
        var dialog=new Dialog<Void>(); dialog.setTitle(heading+" | Leafgram");
        var owner=javafx.stage.Window.getWindows().stream().filter(javafx.stage.Window::isFocused).findFirst().orElse(null);
        if(owner!=null)dialog.initOwner(owner);
        var pane=dialog.getDialogPane(); pane.getStyleClass().addAll("auth-dialog","management-dialog"); FontScale.style(pane);
        var title=label(heading); title.getStyleClass().add("auth-title");
        var body=new VBox(12,title,label(text)); body.setPadding(new Insets(20)); pane.setContent(body); pane.setPrefWidth(460); pane.getButtonTypes().add(ButtonType.CLOSE);styleDialogButtons(pane);dialog.show();
    }
}
