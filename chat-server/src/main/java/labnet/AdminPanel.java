package labnet;
import javax.swing.*;
import java.awt.*;
import java.util.function.Supplier;

/** Optional dashboard controlled by the local server OS user. No new network port. */
final class AdminPanel implements AutoCloseable {
    private JFrame frame;private Timer timer;private volatile boolean closed;
    /** Opens the Swing dashboard with live metrics, a user list and a disconnect action. */
    void show(Supplier<String> metrics,Supplier<String> users,java.util.function.Function<String,java.util.concurrent.CompletableFuture<String>> disconnect){SwingUtilities.invokeLater(()->{
        if(closed)return;if(frame!=null){frame.toFront();return;}
        frame=new JFrame("PMS Chat — Server administration (local)");frame.setDefaultCloseOperation(JFrame.DISPOSE_ON_CLOSE);
        var text=new JTextArea(24,56);text.setEditable(false);text.setFont(new Font(Font.MONOSPACED,Font.PLAIN,13));
        Runnable refresh=()->text.setText("SERVER COUNTERS\n"+metrics.get().replace(';','\n')+"\n\nACTIVE ACCOUNTS\n"+users.get());
        var button=new JButton("Refresh");button.addActionListener(e->refresh.run());frame.add(new JScrollPane(text),BorderLayout.CENTER);var user=new JTextField(16);var revoke=new JButton("Disconnect account / revoke resume tokens");var controls=new JPanel(new FlowLayout(FlowLayout.LEFT));controls.add(button);controls.add(user);controls.add(revoke);frame.add(controls,BorderLayout.SOUTH);
        revoke.addActionListener(e->{String name=user.getText().strip();if(name.isEmpty()||JOptionPane.showConfirmDialog(frame,"Disconnect all devices of "+name+" and revoke resume tokens?","Confirm local administration",JOptionPane.YES_NO_OPTION)!=JOptionPane.YES_OPTION)return;
            revoke.setEnabled(false);disconnect.apply(name).whenComplete((message,error)->SwingUtilities.invokeLater(()->{revoke.setEnabled(true);if(frame!=null){JOptionPane.showMessageDialog(frame,error==null?message:"Operation failed; check server status");refresh.run();}}));});
        timer=new Timer(1500,e->refresh.run());timer.start();refresh.run();
        frame.addWindowListener(new java.awt.event.WindowAdapter(){
            /** Stops the refresh timer and drops the frame reference when the window closes. */
            @Override public void windowClosed(java.awt.event.WindowEvent e){if(timer!=null)timer.stop();frame=null;}});
        frame.pack();frame.setLocationByPlatform(true);frame.setVisible(true);
    });}
    /** Stops dashboard updates and disposes the window on the Swing event thread. */
    @Override public void close(){closed=true;if(GraphicsEnvironment.isHeadless())return;SwingUtilities.invokeLater(()->{if(timer!=null)timer.stop();if(frame!=null)frame.dispose();});}
}
